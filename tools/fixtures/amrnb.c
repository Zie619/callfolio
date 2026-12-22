// Encodes 8 kHz mono s16le PCM (stdin) into an AMR-NB file (stdout) with the "#!AMR\n" header,
// the format the FOCASE ESP32 recorders are expected to store.
#include <opencore-amrnb/interf_enc.h>
#include <stdio.h>
int main(void) {
    void *enc = Encoder_Interface_init(0);
    short pcm[160];
    unsigned char out[64];
    fwrite("#!AMR\n", 1, 6, stdout);
    long n = 0;
    while (fread(pcm, 2, 160, stdin) == 160) {
        int len = Encoder_Interface_Encode(enc, MR122, pcm, out, 0);
        fwrite(out, 1, len, stdout);
        n++;
    }
    Encoder_Interface_exit(enc);
    fprintf(stderr, "%ld frames\n", n);
    return 0;
}
