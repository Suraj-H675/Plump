// SPDX-License-Identifier: CC0-1.0
// File operations, enumeration, rename/delete, long names, cold readback.
#include <nds.h>
#include <fat.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <stdbool.h>
#include <errno.h>
#include <sys/stat.h>
#include <dirent.h>
#include <unistd.h>
static const char folder[]="fat:/Pocket Archive/Travel notes";
static const char oldname[]="fat:/Pocket Archive/Travel notes/First long journal name.bin";
static const char newname[]="fat:/Pocket Archive/Travel notes/Renamed long journal name.bin";
static const char scrap[]="fat:/Pocket Archive/Travel notes/Temporary scratch.txt";
static uint8_t data[3073],check[3073];
static bool directory(const char *p) {return !mkdir(p,0777)||errno==EEXIST;}
static bool write_file(const char *p) {
    FILE *f=fopen(p,"wb");if(!f)return false;
    size_t n=fwrite(data,1,sizeof(data),f);int r=fclose(f);
    return n==sizeof(data)&&!r;
}
static bool read_file(const char *p) {
    FILE *f=fopen(p,"rb");if(!f)return false;
    size_t n=fread(check,1,sizeof(check),f);int x=fgetc(f),r=fclose(f);
    return n==sizeof(check)&&x==EOF&&!r&&!memcmp(data,check,sizeof(data));
}
static void list(void) {
    DIR *d=opendir(folder);if(!d){puts("Empty archive");return;}
    struct dirent *e;while((e=readdir(d)))printf("%s\n",e->d_name);
    closedir(d);
}
static bool create(void) {
    return directory("fat:/Pocket Archive")&&directory(folder)&&write_file(oldname)&&write_file(scrap)&&read_file(oldname);
}
static bool move(void) {
    if(!read_file(oldname)||rename(oldname,newname)||unlink(scrap))return false;
    return read_file(newname);
}
int main(void) {
    consoleDemoInit();lcdSwap();
    for(unsigned i=0;i<sizeof(data);i++)data[i]=(uint8_t)(i*17+39);
    bool ok=fatInitDefault();
    printf("Pocket archive\n%s\nA create / rename / delete\n",ok?"Ready":"FAT unavailable");
    if(ok){if(read_file(newname))puts("Renamed journal verified");else if(read_file(oldname))puts("Original journal verified");list();}
    while(1){
        swiWaitForVBlank();scanKeys();
        if(ok&&(keysDown()&KEY_A)){
            if(read_file(newname))ok=unlink(newname)==0&&rmdir(folder)==0&&rmdir("fat:/Pocket Archive")==0;
            else if(read_file(oldname))ok=move();
            else ok=create();
            puts(ok?"Operation verified":"Operation failed");list();
        }
    }
}
