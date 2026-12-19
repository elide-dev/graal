/* Exercise the early diagnostic with a deterministic synthetic AMD64 feature mask. */
#include "../../substratevm/src/com.oracle.svm.native.libchelper/src/cpuid.c"

int main(void) {
    CPUFeatures mask;
    CPUFeatures host;
    memset(&mask, UINT8_MAX, sizeof(mask));
    memset(&host, 0, sizeof(host));
    mask.fSSE2 = mask.fAVX2 = mask.fAVX512_VBMI = UINT8_MAX - 1;
    host.fSSE2 = 1;
    reportMissingCPUFeatures((const uint8_t *)&mask, (const uint8_t *)&host);
    return 0;
}
