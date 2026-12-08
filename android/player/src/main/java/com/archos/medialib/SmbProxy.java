package com.archos.medialib;

import android.net.Uri;

import java.util.Map;

/** Plezy: Nova's SMB/UPnP streaming proxy is not carried over; Plezy hands the player http(s) URLs only. */
final class SmbProxy {
    static boolean needToStream(String scheme) { return false; }
    static SmbProxy setDataSource(Uri uri, IMediaPlayer mp, Map<String, String> headers) {
        throw new IllegalArgumentException("SMB streaming is not supported");
    }
    static SmbProxy setDataSource(Uri uri, IMediaMetadataRetriever mr, Map<String, String> headers) {
        throw new IllegalArgumentException("SMB streaming is not supported");
    }
    void stop() { }
    int doesCurrentFileExists() { return -1; }
}
