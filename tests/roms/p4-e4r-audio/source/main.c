// SPDX-License-Identifier: CC0-1.0
// Original DS diagnostic: continuous animation, repeating nonzero PCM,
// real EEPROM bus and interactive controls. No commercial content.
#include <nds.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#define ADDRESS 0x240
static uint8_t bytes[32],check[32];
static int16_t wave[256] __attribute__((aligned(32)));
int main(void) {
    consoleDemoInit();lcdSwap();sysSetCardOwner(BUS_OWNER_ARM9);
    soundEnable();
    for(unsigned i=0;i<256;i++) wave[i]=i<128?3500:-3500;
    DC_FlushRange(wave,sizeof(wave));
    soundPlaySample(wave,SoundFormat_16Bit,sizeof(wave),32768,40,64,true,0);
    cardReadEeprom(ADDRESS,bytes,sizeof(bytes),2);
    unsigned step=0,frame=0;
    if(!memcmp(bytes,"E4MEEP",6))step=bytes[6];
    printf("Plump audio / motion test\nRestored step %u\nA: next EEPROM pattern\n",step);
    while(1) {
        swiWaitForVBlank();scanKeys();frame++;
        if((frame&3)==0) {
            printf("\x1b[7;1HFrame %08lu\x1b[9;1H", (unsigned long)frame);
            for(unsigned i=0;i<24;i++) putchar(i==(frame/4)%24?'#':'.');
            printf("\x1b[11;1HKeys %04x ",(unsigned)keysHeld());
        }
        if(keysDown()&KEY_A) {
            step=(step+1)%255;
            memcpy(bytes,"E4MEEP",6);bytes[6]=step;
            for(unsigned i=7;i<sizeof(bytes);i++)bytes[i]=(uint8_t)(step*17+i*23);
            cardWriteEeprom(ADDRESS,bytes,sizeof(bytes),2);
            cardReadEeprom(ADDRESS,check,sizeof(check),2);
            printf("\x1b[13;1HStep %u %s     ",step,!memcmp(bytes,check,sizeof(bytes))?"verified":"failed");
        }
    }
}
