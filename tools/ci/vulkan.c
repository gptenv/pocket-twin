// Render through a real swapchain with Mesa's headless Vulkan surface.
#define VIEWER_TEST_READBACK
#include "../../app/src/main/cpp/display.c"
#include <stdio.h>

int main(void) {
    Viewer *v = calloc(1,sizeof(*v));
    if (!v || !init_viewer(v,NULL,800,600)) {
        fputs("Cannot create Vulkan test surface\n",stderr);
        release_viewer(v);
        return 1;
    }
    VkPhysicalDeviceProperties info;
    vkGetPhysicalDeviceProperties(v->gpu, &info);
    printf("Vulkan display test on %s\n",info.deviceName);
    if (resize(v,0,600) || resize(v,4096,4096)) return 1;
    const uint32_t sizes[][2]={{720,1280},{1024,768},{640,800},{640,800},{1280,720}};
    for (unsigned i=0; i<sizeof(sizes)/sizeof(sizes[0]); i++) {
        if (!resize(v,sizes[i][0],sizes[i][1])) return 1;
        uint32_t *pixels=v->mapped;
        uint32_t color = 0xff000000u | ((i+1)<<12);
        for (uint32_t j=0; j<v->w*v->h; ++j) pixels[j]=color;
        if (!present(v)) return 1;
        bool bars = v->w*v->size.height != v->h*v->size.width;
        if (pixels[0] != (bars ? 0xff000000u : color) || pixels[1] != color) {
            fprintf(stderr,"Unexpected frame %u corner %08x center %08x\n",i,pixels[0],pixels[1]);
            return 1;
        }
    }
    release_viewer(v);
    puts("Verified center and corner pixels on five Vulkan frames across orientation changes.");
    return 0;
}
