// SPDX-License-Identifier: CC0-1.0
// A separate, input-driven filesystem workload, not the Alpha/Beta record format.
#include <nds.h>
#include <fat.h>
#include <errno.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>

static const volatile uint8_t rom_payload[300 * 1024] = { 0x73, 0x19, 0x4a };
static uint8_t data[8192];
static unsigned visits;

static int read_save(void) {
    FILE *f=fopen("fat:/world/visits.txt","rb");
    if (!f) return errno==ENOENT ? 0 : -1;
    unsigned value=0;
    int count=fscanf(f,"%u",&value);
    int closed=fclose(f);
    if (count!=1 || closed || value>100000) return -1;
    visits=value;
    return 0;
}

static int save_world(void) {
    if (mkdir("fat:/world",0777) && errno!=EEXIST) return -1;
    // Alternate a file length across cluster boundaries, including truncation.
    unsigned length=visits%2 ? 7311 : 1025;
    for (unsigned i=0;i<length;i++) data[i]=(uint8_t)(i*29+visits*17);
    FILE *f=fopen("fat:/world/terrain.bin","wb");
    if (!f) return -1;
    size_t written=fwrite(data,1,length,f);
    int closed=fclose(f);
    if (written!=length || closed) return -1;
    f=fopen("fat:/world/terrain.bin","rb");
    if (!f) return -1;
    memset(data,0,sizeof(data));
    size_t count=fread(data,1,sizeof(data),f);
    closed=fclose(f);
    if (closed || count!=length) return -1;
    for (unsigned i=0;i<length;i++) if(data[i]!=(uint8_t)(i*29+visits*17)) return -1;
    f=fopen("fat:/world/visits.txt","wb");
    if(!f) return -1;
    int result=fprintf(f,"%u\n",visits);
    closed=fclose(f);
    return result>0 && !closed ? 0 : -1;
}

int main(void) {
    consoleDemoInit();
    int ok=fatInitDefault() && !read_save();
    printf("E4L filesystem: %s, visits=%u\n",ok?"ready":"error",visits);
    printf("A: update files  B: rewrite same values\n");
    unsigned frame=0;
    while(1) {
        swiWaitForVBlank();
        scanKeys();
        unsigned pressed=keysDown();
        if (ok && (pressed&(KEY_A|KEY_B))) {
            if (pressed&KEY_A) visits++;
            ok=!save_world();
            printf("%s visits=%u\n",ok?"Saved":"Error",visits);
        }
        // A genuine ROM payload of a different padded size; read at runtime.
        if(rom_payload[frame++ % sizeof(rom_payload)]==255) printf("payload\n");
    }
}
