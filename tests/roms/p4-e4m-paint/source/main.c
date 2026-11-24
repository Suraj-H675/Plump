// SPDX-License-Identifier: CC0-1.0
// Independent input-driven tile painting workload with a long-name native file.
// Its save format is for test readback only; Plump never interprets it.
#include <nds.h>
#include <fat.h>
#include <stdio.h>
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <errno.h>
static uint8_t canvas[16*12];
static int16_t tone[4096] __attribute__((aligned(4)));
static const char path[]="fat:/Pocket painting.bin";
static const uint16_t colors[]={RGB15(2,2,3),RGB15(28,6,8),RGB15(5,28,10),RGB15(5,12,31)};

static bool load_canvas(void) {
    FILE *f=fopen(path,"rb");
    if(!f)return errno==ENOENT;
    size_t n=fread(canvas,1,sizeof(canvas),f);
    int extra=fgetc(f),r=fclose(f);
    if(n!=sizeof(canvas)||extra!=EOF||r)return false;
    for(unsigned i=0;i<sizeof(canvas);i++)if(canvas[i]>3)return false;
    return true;
}
static bool save_canvas(void) {
    FILE *f=fopen(path,"wb");
    if(!f)return false;
    size_t n=fwrite(canvas,1,sizeof(canvas),f);
    int r=fclose(f);
    if(n!=sizeof(canvas)||r)return false;
    uint8_t verify[sizeof(canvas)];
    f=fopen(path,"rb");
    if(!f)return false;
    n=fread(verify,1,sizeof(verify),f);r=fclose(f);
    return n==sizeof(verify)&&!r&&!memcmp(canvas,verify,sizeof(canvas));
}
static void draw(void) {
    for(unsigned y=0;y<192;y++)for(unsigned x=0;x<256;x++) {
        uint16_t c=colors[canvas[(y/16)*16+x/16]];
        VRAM_A[y*256+x]=BIT(15)|((x%16==0||y%16==0)?RGB15(10,10,10):c);
    }
}
int main(void) {
    consoleDemoInit();
    videoSetMode(MODE_FB0);
    vramSetBankA(VRAM_A_LCD);
    soundEnable();
    for(unsigned i=0;i<sizeof(tone)/sizeof(*tone);i++)tone[i]=(i%48<24?3600:-3600);
    DC_FlushRange(tone,sizeof(tone));
    bool ok=fatInitDefault()&&load_canvas();
    printf("Pocket tile painter\n%s\nA: paint  B: erase last\nTap: paint at position\n",ok?"Ready":"Storage unavailable");
    draw();
    while(1) {
        swiWaitForVBlank();scanKeys();
        unsigned key=keysDown();
        if(!ok)continue;
        int selected=-1;
        if(key&KEY_A)for(unsigned i=0;i<sizeof(canvas);i++){if(!canvas[i]){selected=i;break;}}
        if(key&KEY_B)for(int i=sizeof(canvas)-1;i>=0;i--){if(canvas[i]){selected=i;break;}}
        if(key&KEY_TOUCH) {
            touchPosition t;touchRead(&t);
            if(t.px<256 && t.py<192)selected=(t.py/16)*16+t.px/16;
        }
        if(selected>=0) {
            canvas[selected]=(key&KEY_B)?0:1+selected%3;
            ok=save_canvas();
            printf("%s tile %d\n",ok?"Saved":"Failed",selected);
            draw();
            soundPlaySample(tone,SoundFormat_16Bit,sizeof(tone),22050,96,64,false,0);
        }
    }
}
