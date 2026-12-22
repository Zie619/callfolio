// Encodes 16 kHz mono s16le PCM (stdin) into the recorder's sz/sz2 format:
// back-to-back raw Opus packets, 20 ms each, CBR 16 kbps = exactly 40 bytes, no container.
#include <opus/opus.h>
#include <stdio.h>
int main(void) {
    int err;
    OpusEncoder *enc = opus_encoder_create(16000, 1, OPUS_APPLICATION_VOIP, &err);
    if (err != OPUS_OK) { fprintf(stderr, "init %d\n", err); return 1; }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(16000));
    opus_encoder_ctl(enc, OPUS_SET_VBR(0));
    short pcm[320];
    unsigned char pkt[256];
    long n = 0, bad = 0;
    while (fread(pcm, 2, 320, stdin) == 320) {
        int len = opus_encode(enc, pcm, 320, pkt, sizeof pkt);
        if (len != 40) { bad++; continue; }
        fwrite(pkt, 1, 40, stdout);
        n++;
    }
    fprintf(stderr, "%ld packets of 40 bytes, %ld skipped\n", n, bad);
    opus_encoder_destroy(enc);
    return 0;
}
