#include <opus.h>
#include <cstdio>
int main(int argc,char **argv) {
    if (argc!=2) return 1;
    FILE *f=fopen(argv[1],"rb"); if (!f) return 2;
    unsigned char packet[4096]; size_t n=fread(packet,1,sizeof(packet),f); fclose(f);
    int err=0; OpusDecoder *d=opus_decoder_create(48000,2,&err); if (!d || err) return 3;
    opus_int16 output[1920]; int frames=opus_decode(d,packet,static_cast<opus_int32>(n),output,960,0); opus_decoder_destroy(d);
    return frames==960 ? 0 : 4;
}
