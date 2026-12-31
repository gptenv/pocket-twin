// Tiny test-only Linux guest: report evdev events received from virtual hardware.
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define N 32
int main(void) {
    struct pollfd fds[N];
    char names[N][128];
    int used=0, touch=0, tablet=0, keyboard=0;
    setvbuf(stdout,NULL,_IONBF,0);
    for(int attempt=0;attempt<40;attempt++) {
        used=touch=tablet=keyboard=0;
        for(int i=0;i<N;i++) {
            char path[64];
            snprintf(path,sizeof(path),"/dev/input/event%d",i);
            int fd=open(path,O_RDONLY|O_NONBLOCK);
            if(fd<0) continue;
            if(ioctl(fd,EVIOCGNAME(sizeof(names[used])),names[used])<0) {close(fd);continue;}
            fds[used]=(struct pollfd){.fd=fd,.events=POLLIN};
            if(strstr(names[used],"MultiTouch")) touch=1;
            if(strstr(names[used],"Tablet")) tablet=1;
            if(strstr(names[used],"Virtio Keyboard")) keyboard=1;
            used++;
        }
        if(touch && tablet && keyboard) break;
        for(int i=0;i<used;i++)close(fds[i].fd);
        usleep(250000);
    }
    if(!touch || !tablet || !keyboard) {puts("MISSING INPUT DEVICES");return 1;}
    for(int i=0;i<used;i++) {
        unsigned char bits[(KEY_MAX+8)/8]={0};
        ioctl(fds[i].fd,EVIOCGBIT(EV_KEY,sizeof(bits)),bits);
        printf("DEVICE|%s|touch-button=%d\n",names[i],!!(bits[BTN_TOUCH/8]&(1u<<(BTN_TOUCH%8))));
    }
    puts("INPUT READY");
    while(poll(fds,used,-1)>=0) {
        for(int i=0;i<used;i++) if(fds[i].revents&POLLIN) {
            struct input_event e;
            while(read(fds[i].fd,&e,sizeof(e))==sizeof(e)) {
                if(e.type!=EV_SYN && e.type!=EV_MSC)
                    printf("EVENT|%s|%u|%u|%d\n",names[i],e.type,e.code,e.value);
            }
        }
    }
    return 1;
}
