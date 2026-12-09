// SlopFlix subtitle auto-sync (experimental): reads one stretch of a film's audio with SlopFlix's own FFmpeg and marks,
// every 20 ms, whether someone is talking. Only the audio is decoded (the dialogue's centre channel when the track has
// one); the video is read past, not decoded. The speech mark is energy in the voice band (250-3500 Hz) above the
// stretch's own noise floor, kept only where it rises and falls like syllables (steady music doesn't), with short
// pauses bridged and lone blips dropped. Kotlin side: com.edde746.plezy.nova.SpeechReader / SubtitleAutoSync.
#include <jni.h>
#include <android/log.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define TAG "SpeechReader"
#define RATE 16000
#define FRAME_MS 20
#define FRAME_N (RATE * FRAME_MS / 1000)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

static char g_info[768];
static volatile int g_abort;
static int64_t g_deadline_ms;

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

// While seeking by the file's index: how much it may read. A file whose index FFmpeg can't use (an MKV with cues
// for the video only, or none) is otherwise read from the start up to the position: hundreds of MB.
#define SEEK_BUDGET (24LL << 20)
static AVFormatContext *g_seek_fc;

static int interrupt_cb(void *opaque) {
    (void)opaque;
    if (g_seek_fc && g_seek_fc->pb && g_seek_fc->pb->bytes_read > SEEK_BUDGET) return 1;
    return g_abort || now_ms() > g_deadline_ms;
}

// RBJ biquad
typedef struct { float b0, b1, b2, a1, a2, z1, z2; } Biquad;

static void biquad_init(Biquad *q, int highpass, float freq, float qv) {
    float w = 2.0f * (float)M_PI * freq / RATE, c = cosf(w), s = sinf(w), alpha = s / (2.0f * qv);
    float a0 = 1.0f + alpha;
    if (highpass) {
        q->b0 = (1.0f + c) / 2.0f; q->b1 = -(1.0f + c); q->b2 = (1.0f + c) / 2.0f;
    } else {
        q->b0 = (1.0f - c) / 2.0f; q->b1 = 1.0f - c; q->b2 = (1.0f - c) / 2.0f;
    }
    q->a1 = -2.0f * c; q->a2 = 1.0f - alpha;
    q->b0 /= a0; q->b1 /= a0; q->b2 /= a0; q->a1 /= a0; q->a2 /= a0;
    q->z1 = q->z2 = 0.0f;
}

static inline float biquad_run(Biquad *q, float x) {
    float y = q->b0 * x + q->z1;
    q->z1 = q->b1 * x - q->a1 * y + q->z2;
    q->z2 = q->b2 * x - q->a2 * y;
    return y;
}

static int cmp_float(const void *a, const void *b) {
    float x = *(const float *)a, y = *(const float *)b;
    return x < y ? -1 : x > y;
}

// Marks speech in pcm (n samples at RATE): one byte per FRAME_MS. Returns the share of speech frames, fills the stats.
static float detect_speech(const float *pcm, int n, unsigned char *mask, int frames, float *noise_db, float *thr_db) {
    Biquad hp, lp;
    biquad_init(&hp, 1, 250.0f, 0.707f);
    biquad_init(&lp, 0, 3500.0f, 0.707f);
    float *e = malloc(sizeof(float) * frames), *sorted = malloc(sizeof(float) * frames);
    int valid = 0;
    for (int f = 0; f < frames; f++) {
        double acc = 0.0;
        int any = 0;
        for (int i = 0; i < FRAME_N; i++) {
            int k = f * FRAME_N + i;
            float x = k < n ? pcm[k] : 0.0f;
            if (x != 0.0f) any = 1;
            float y = biquad_run(&lp, biquad_run(&hp, x));
            acc += (double)y * y;
        }
        e[f] = any ? (float)(10.0 * log10(acc / FRAME_N + 1e-12)) : -120.0f;
        if (e[f] > -100.0f) sorted[valid++] = e[f];
    }
    float noise = -60.0f;
    if (valid > 0) {
        qsort(sorted, valid, sizeof(float), cmp_float);
        noise = sorted[valid / 5];                                  // 20th percentile: the quiet floor
    }
    float thr = noise + 9.0f;
    if (thr < -55.0f) thr = -55.0f;                                  // digital silence must not make hiss speech
    // Syllables: energy swings within ~0.4 s; steady music and hum don't.
    const int half = 10;
    int speech = 0;
    for (int f = 0; f < frames; f++) {
        int a = f - half < 0 ? 0 : f - half, b = f + half >= frames ? frames - 1 : f + half;
        double s = 0.0, s2 = 0.0;
        for (int i = a; i <= b; i++) { s += e[i]; s2 += (double)e[i] * e[i]; }
        int cnt = b - a + 1;
        double mean = s / cnt, sd = sqrt(fmax(0.0, s2 / cnt - mean * mean));
        mask[f] = (e[f] > thr && sd > 3.0) ? 1 : 0;
    }
    // Bridge pauses up to 200 ms, then drop runs shorter than 100 ms.
    int last = -1000;
    for (int f = 0; f < frames; f++) {
        if (!mask[f]) continue;
        if (f - last > 1 && f - last <= 10 && last >= 0) for (int i = last + 1; i < f; i++) mask[i] = 1;
        last = f;
    }
    for (int f = 0; f < frames;) {
        if (!mask[f]) { f++; continue; }
        int g = f;
        while (g < frames && mask[g]) g++;
        if (g - f < 5) for (int i = f; i < g; i++) mask[i] = 0;
        f = g;
    }
    for (int f = 0; f < frames; f++) speech += mask[f];
    free(e);
    free(sorted);
    *noise_db = noise;
    *thr_db = thr;
    return frames ? (float)speech / frames : 0.0f;
}

JNIEXPORT void JNICALL Java_com_edde746_plezy_nova_SpeechReader_nativeAbort(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    g_abort = 1;
}

JNIEXPORT jstring JNICALL Java_com_edde746_plezy_nova_SpeechReader_nativeInfo(JNIEnv *env, jclass cls) {
    (void)cls;
    return (*env)->NewStringUTF(env, g_info);
}

// url, request headers ("Name: value\r\n" lines), the n-th audio track, the stretch [start, start + duration) in
// seconds, a time limit. Returns the speech mask (one byte per 20 ms from start) or null; nativeInfo() says how it went.
JNIEXPORT jbyteArray JNICALL Java_com_edde746_plezy_nova_SpeechReader_nativeRead(JNIEnv *env, jclass cls, jstring jurl,
        jstring jheaders, jint audio_index, jdouble start, jdouble duration, jint limit_ms) {
    (void)cls;
    static int net_init;
    if (!net_init) { avformat_network_init(); net_init = 1; }
    g_abort = 0;
    g_info[0] = 0;
    const int64_t t0 = now_ms();
    g_deadline_ms = t0 + (limit_ms > 0 ? limit_ms : 60000);
    const char *url = (*env)->GetStringUTFChars(env, jurl, NULL);
    const char *headers = jheaders ? (*env)->GetStringUTFChars(env, jheaders, NULL) : NULL;

    AVFormatContext *fc = avformat_alloc_context();
    AVCodecContext *dc = NULL;
    SwrContext *swr = NULL;
    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    float *pcm = NULL, *tmp[64] = {0};
    int tmp_cap = 0;
    jbyteArray result = NULL;
    char err[96] = "";
    int64_t t_open = 0, t_seek = 0, bytes = 0;
    int nch = 0, center = -1, decoded = 0, packets = 0, throttled = 0;
    long heard = 0;                                                  // samples from start that hold decoded audio
    const char *cut = NULL;
    AVChannelLayout layout = {0};
    const char *codec = "?";

    int stream = -1, r = 0, held = 0;
    AVStream *st = NULL;
    double t0s = 0.0, landed = -1.0;
    int byte_tries = 0;
    const char *seek_how = "index";
    for (int attempt = 0; attempt < 2; attempt++) {
    if (attempt == 1) {
        // The index seek read too much: open again and jump by byte position, guessed from the bitrate and
        // corrected from the time of the first audio packet found (samples are placed by their own time anyway).
        avcodec_free_context(&dc);
        avformat_close_input(&fc);
        fc = avformat_alloc_context();
        seek_how = "bytes";
    }
    fc->interrupt_callback.callback = interrupt_cb;
    AVDictionary *opt = NULL;
    if (headers && headers[0]) av_dict_set(&opt, "headers", headers, 0);
    av_dict_set(&opt, "rw_timeout", "15000000", 0);
    av_dict_set(&opt, "seekable", "1", 0);
    av_dict_set(&opt, "probesize", "5000000", 0);
    av_dict_set(&opt, "analyzeduration", "2000000", 0);
    r = avformat_open_input(&fc, url, NULL, &opt);
    av_dict_free(&opt);
    if (r < 0) { av_strerror(r, err, sizeof err); fc = NULL; goto done; }
    if ((r = avformat_find_stream_info(fc, NULL)) < 0) { av_strerror(r, err, sizeof err); goto done; }
    if (attempt == 0) t_open = now_ms() - t0;

    stream = -1;
    int seen = 0;
    for (unsigned i = 0; i < fc->nb_streams; i++) {
        if (fc->streams[i]->codecpar->codec_type != AVMEDIA_TYPE_AUDIO) continue;
        if (seen++ == audio_index) { stream = (int)i; break; }
    }
    if (stream < 0) stream = av_find_best_stream(fc, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    if (stream < 0) { snprintf(err, sizeof err, "no audio track"); goto done; }
    st = fc->streams[stream];
    const AVCodec *dec = avcodec_find_decoder(st->codecpar->codec_id);
    if (!dec) { snprintf(err, sizeof err, "no decoder"); goto done; }
    codec = dec->name;
    dc = avcodec_alloc_context3(dec);
    avcodec_parameters_to_context(dc, st->codecpar);
    if ((r = avcodec_open2(dc, dec, NULL)) < 0) { av_strerror(r, err, sizeof err); goto done; }

    // Times count from the file's own start (a TS stream starts at a second or more), as the player shows them.
    t0s = fc->start_time != AV_NOPTS_VALUE ? fc->start_time / (double)AV_TIME_BASE : 0.0;
    if (attempt == 0) {
        const int64_t ts = (int64_t)((start + t0s) * AV_TIME_BASE);
        g_seek_fc = fc;
        r = avformat_seek_file(fc, -1, INT64_MIN, ts, ts, 0);
        int over = fc->pb && fc->pb->bytes_read > SEEK_BUDGET;
        g_seek_fc = NULL;
        if (over && !g_abort && now_ms() <= g_deadline_ms) { LOGW("index seek read over %lld MB: by bytes", SEEK_BUDGET >> 20); continue; }
        if (r < 0) { av_strerror(r, err, sizeof err); goto done; }
        break;
    }
    const int64_t size = fc->pb ? avio_size(fc->pb) : -1;
    const double dur = fc->duration > 0 ? fc->duration / (double)AV_TIME_BASE : 0.0;
    if (size <= 0 || dur <= 0) { snprintf(err, sizeof err, "can't seek: no index, size or duration"); goto done; }
    const double tbs = av_q2d(st->time_base);
    int64_t pos = (int64_t)(size * ((start - 8.0) / dur));
    for (byte_tries = 1; byte_tries <= 6; byte_tries++) {
        if (pos < 0) pos = 0;
        if (pos > size - 1) pos = size - 1;
        if ((r = av_seek_frame(fc, -1, pos, AVSEEK_FLAG_BYTE)) < 0) { av_strerror(r, err, sizeof err); goto done; }
        double t = -1.0;
        for (int n = 0; n < 5000 && av_read_frame(fc, pkt) >= 0; n++) {
            int mine = pkt->stream_index == stream && pkt->pts != AV_NOPTS_VALUE;
            if (mine) t = pkt->pts * tbs - t0s;
            // Landed up to 30 s before the stretch: decoding goes on from this very packet (no second jump).
            if (mine && t <= start && t >= start - 30.0) { held = 1; break; }
            av_packet_unref(pkt);
            if (mine) break;
        }
        if (t < 0) { snprintf(err, sizeof err, "can't seek: no audio after a byte jump"); goto done; }
        landed = t;
        if (held) break;
        if (t > start) pos -= (int64_t)(size * ((t - start + 10.0) / dur));
        else pos += (int64_t)(size * ((start - t - 8.0) / dur));
    }
    if (!held) { snprintf(err, sizeof err, "can't seek: byte jumps didn't land (last at %.0f s)", landed); goto done; }
    break;
    }
    t_seek = now_ms() - t0 - t_open;
    // Only now the other tracks are skipped: FFmpeg seeks by its default track, and with the video marked skipped it
    // takes the audio, which an MKV's index usually doesn't cover, and reads the file from its start.
    for (unsigned i = 0; i < fc->nb_streams; i++) fc->streams[i]->discard = (int)i == stream ? AVDISCARD_DEFAULT : AVDISCARD_ALL;

    const int total = (int)(duration * RATE);
    int frames = total / FRAME_N;
    pcm = calloc(total, sizeof(float));
    if (!pcm) { snprintf(err, sizeof err, "out of memory"); goto done; }
    const double tb = av_q2d(st->time_base);
    int fmt = -1, rate = 0;
    int finished = 0;
    // However it sought, one read may not download more than this: a high-bitrate film (a 4K remux is 8 MB a second)
    // gives a shorter stretch, what was decoded up to there (the mask ends where the audio does).
    const int64_t bytes0 = fc->pb ? fc->pb->bytes_read : 0;
    // A film over 20 Mbit/s is read at 5 MB a second at most: read flat out on its own connection, it would take the
    // line from the film that is playing.
    const int64_t file_size = fc->pb ? avio_size(fc->pb) : -1;
    const double file_dur = fc->duration > 0 ? fc->duration / (double)AV_TIME_BASE : 0.0;
    const double file_rate = fc->bit_rate > 0 ? fc->bit_rate / 8.0 : (file_size > 0 && file_dur > 0 ? file_size / file_dur : 0.0);
    throttled = file_rate > 2500000.0;
    const int64_t t_read0 = now_ms();
    while (!finished && (held || av_read_frame(fc, pkt) >= 0)) {
        held = 0;
        if (fc->pb && fc->pb->bytes_read - bytes0 > (300LL << 20)) { cut = "300 MB"; av_packet_unref(pkt); break; }
        if (throttled && fc->pb) {
            const int64_t due = (fc->pb->bytes_read - bytes0) / 5000 - (now_ms() - t_read0);   // ms ahead of 5 MB/s
            if (due > 20 && !g_abort) { struct timespec ts = { 0, (long)(due > 200 ? 200 : due) * 1000000L }; nanosleep(&ts, NULL); }
        }
        if (pkt->stream_index != stream) { av_packet_unref(pkt); continue; }
        packets++;
        if (avcodec_send_packet(dc, pkt) < 0) { av_packet_unref(pkt); continue; }
        av_packet_unref(pkt);
        while (avcodec_receive_frame(dc, frame) >= 0) {
            int64_t pts = frame->best_effort_timestamp;
            if (pts == AV_NOPTS_VALUE) { av_frame_unref(frame); continue; }
            double t = pts * tb - t0s - start;
            if (t > duration) { finished = 1; av_frame_unref(frame); break; }
            if (!swr || frame->format != fmt || frame->sample_rate != rate ||
                av_channel_layout_compare(&frame->ch_layout, &layout) != 0) {
                swr_free(&swr);
                av_channel_layout_uninit(&layout);
                av_channel_layout_copy(&layout, &frame->ch_layout);
                fmt = frame->format;
                rate = frame->sample_rate;
                nch = layout.nb_channels > 64 ? 64 : layout.nb_channels;
                center = av_channel_layout_index_from_channel(&layout, AV_CHAN_FRONT_CENTER);
                if (layout.nb_channels < 3) center = -1;            // mono/stereo: mix them
                if (swr_alloc_set_opts2(&swr, &layout, AV_SAMPLE_FMT_FLTP, RATE, &layout, fmt, rate, 0, NULL) < 0 ||
                    swr_init(swr) < 0) { snprintf(err, sizeof err, "resampler"); av_frame_unref(frame); goto done; }
            }
            int out = swr_get_out_samples(swr, frame->nb_samples);
            if (out > tmp_cap) {
                for (int c = 0; c < nch; c++) { free(tmp[c]); tmp[c] = malloc(sizeof(float) * out); }
                tmp_cap = out;
            }
            int got = swr_convert(swr, (uint8_t **)tmp, out, (const uint8_t **)frame->extended_data, frame->nb_samples);
            long pos = lround(t * RATE);
            for (int i = 0; i < got; i++, pos++) {
                if (pos < 0 || pos >= total) continue;
                float v;
                if (center >= 0) v = tmp[center][i];
                else { v = 0.0f; for (int c = 0; c < nch; c++) v += tmp[c][i]; v /= nch > 0 ? nch : 1; }
                pcm[pos] = v;
            }
            if (pos > heard) heard = pos > total ? total : pos;
            decoded++;
            av_frame_unref(frame);
        }
    }
    if (fc->pb) bytes = fc->pb->bytes_read;
    if (decoded == 0) { snprintf(err, sizeof err, g_abort ? "stopped" : (now_ms() > g_deadline_ms ? "time limit" : "no audio decoded")); goto done; }
    // Stopped before the stretch's end (the byte limit, the time limit, a dropped connection): what was heard counts,
    // the rest is not silence. Under 20 s is too little to place.
    if (!finished && heard / FRAME_N < frames) {
        if (!cut) cut = g_abort ? "stopped" : (now_ms() > g_deadline_ms ? "the time limit" : "the file's end");
        frames = (int)(heard / FRAME_N);
        if (g_abort || frames < 20 * 1000 / FRAME_MS) { snprintf(err, sizeof err, "%s after %d s of audio", cut, frames * FRAME_MS / 1000); goto done; }
    } else cut = NULL;

    unsigned char *mask = malloc(frames);
    if (!mask) { snprintf(err, sizeof err, "out of memory"); goto done; }
    float noise = 0.0f, thr = 0.0f;
    const int64_t t_vad = now_ms();
    float share = detect_speech(pcm, frames * FRAME_N, mask, frames, &noise, &thr);
    result = (*env)->NewByteArray(env, frames);
    (*env)->SetByteArrayRegion(env, result, 0, frames, (const jbyte *)mask);
    free(mask);
    snprintf(g_info, sizeof g_info,
        "%s, seek by %s%s; codec %s, %d ch, %s; %.1f MB read in %lld ms (open %lld ms, seek %lld ms, speech detection %lld ms); "
        "%d packets, %d frames decoded, %d s heard%s%s%s%s; noise %.1f dB, threshold %.1f dB, speech %.0f%%",
        fc->iformat ? fc->iformat->name : "?", seek_how, byte_tries ? (landed >= 0 ? " (landed ok)" : "") : "",
        codec, nch, center >= 0 ? "centre channel" : "channels mixed", bytes / 1048576.0, (long long)(now_ms() - t0),
        (long long)t_open, (long long)t_seek, (long long)(now_ms() - t_vad), packets, decoded, frames * FRAME_MS / 1000,
        cut ? " (cut short by " : "", cut ? cut : "", cut ? ")" : "", throttled ? ", read at 5 MB/s" : "", noise, thr, share * 100.0f);

done:
    av_channel_layout_uninit(&layout);
    if (!result) {
        if (fc && fc->pb) bytes = fc->pb->bytes_read;
        snprintf(g_info, sizeof g_info, "failed: %s (codec %s, %.1f MB read in %lld ms)", err[0] ? err : "unknown", codec,
            bytes / 1048576.0, (long long)(now_ms() - t0));
        LOGW("%s", g_info);
    }
    for (int c = 0; c < 64; c++) free(tmp[c]);
    free(pcm);
    swr_free(&swr);
    avcodec_free_context(&dc);
    if (fc) avformat_close_input(&fc);
    av_frame_free(&frame);
    av_packet_free(&pkt);
    (*env)->ReleaseStringUTFChars(env, jurl, url);
    if (headers) (*env)->ReleaseStringUTFChars(env, jheaders, headers);
    return result;
}
