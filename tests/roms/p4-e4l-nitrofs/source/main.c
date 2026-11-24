// SPDX-License-Identifier: CC0-1.0
// Read-only resource workload: report verified bytes as a real framebuffer color.
#include <nds.h>
#include <filesystem.h>
#include <stdio.h>
#include <string.h>

int main(void) {
    videoSetMode(MODE_FB0);
    vramSetBankA(VRAM_A_LCD);
    const char expected[]="Plump E4L read-only NitroFS payload\n";
    char actual[64]={0};
    int ok=0;
    if(nitroFSInit(NULL)) {
        FILE *f=fopen("nitro:/payload.txt","rb");
        if(f) {
            size_t count=fread(actual,1,sizeof(actual),f);
            ok=!fclose(f) && count==sizeof(expected)-1 && !memcmp(actual,expected,count);
        }
    }
    u16 color=BIT(15)|(ok?RGB15(0,31,0):RGB15(31,0,0));
    for(unsigned i=0;i<256*192;i++) VRAM_A[i]=color;
    while(1) swiWaitForVBlank();
}
