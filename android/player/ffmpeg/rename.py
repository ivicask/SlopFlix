import sys,os
src,dst=sys.argv[1],sys.argv[2]; os.makedirs(dst,exist_ok=True)
names={'libavcodec':'libnvcodec','libavformat':'libnvformat','libavfilter':'libnvfilter','libavutil':'libnvutil','libswscale':'libnwscale','libswresample':'libnwresample'}
for a,b in names.items():
    data=open(os.path.join(src,a+'.so'),'rb').read()
    for x,y in names.items():
        assert len(x)==len(y); data=data.replace((x+'.so').encode(),(y+'.so').encode())
    open(os.path.join(dst,b+'.so'),'wb').write(data)
    print(b, len(data))
