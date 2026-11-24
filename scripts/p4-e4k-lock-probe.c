/* Disposable E4K device test: hold the existing POSIX global lock from an
 * independent run-as process. Never creates, removes or writes the inode.
 * Run only with the disposable app UID and its package data directory as cwd.
 */
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <limits.h>
int main(void) {
    char cwd[PATH_MAX];
    if (!getcwd(cwd,sizeof(cwd))) return 2;
    const char *name=strrchr(cwd,'/');
    if (!name || strcmp(name+1,"dev.plump.emulator.e4coord")) return 2;
    int fd=open("files/E4K_STORAGE.lock",O_RDWR|O_NOFOLLOW|O_CLOEXEC);
    struct stat s;
    if (fd<0 || fstat(fd,&s) || !S_ISREG(s.st_mode) || s.st_nlink!=1 || s.st_size!=0 || s.st_uid!=getuid()) return 3;
    struct flock lock={.l_type=F_WRLCK,.l_whence=SEEK_SET,.l_start=0,.l_len=0};
    if (fcntl(fd,F_SETLK,&lock)) {perror("global lock");return 4;}
    alarm(90);
    puts("DEVICE_GLOBAL_HELD");fflush(stdout);
    char release;
    if (read(STDIN_FILENO,&release,1)!=1) return 5;
    lock.l_type=F_UNLCK;
    if (fcntl(fd,F_SETLK,&lock) || close(fd)) return 6;
    puts("DEVICE_GLOBAL_RELEASED");
    return 0;
}
