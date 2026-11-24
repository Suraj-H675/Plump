// SPDX-License-Identifier: CC0-1.0
// Invented retail-classified ROM exercises the actual DS EEPROM bus.
// No commercial game bytes. The test reads/writes a distinct 32-byte record.
#include <nds.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#define ADDRESS 0x240
static uint8_t bytes[32],check[32];
int main(void) {
    consoleDemoInit();lcdSwap();sysSetCardOwner(BUS_OWNER_ARM9);
    cardReadEeprom(ADDRESS,bytes,sizeof(bytes),2);
    unsigned step=0;
    if(!memcmp(bytes,"E4MEEP",6))step=bytes[6];
    printf("EEPROM pattern test\nRestored step %u\nA: next pattern\n",step);
    while(1) {
        swiWaitForVBlank();scanKeys();
        if(keysDown()&KEY_A) {
            step=(step+1)%255;
            memcpy(bytes,"E4MEEP",6);bytes[6]=step;
            for(unsigned i=7;i<sizeof(bytes);i++)bytes[i]=(uint8_t)(step*17+i*23);
            cardWriteEeprom(ADDRESS,bytes,sizeof(bytes),2);
            cardReadEeprom(ADDRESS,check,sizeof(check),2);
            printf("Step %u %s\n",step,!memcmp(bytes,check,sizeof(bytes))?"verified":"failed");
        }
    }
}
