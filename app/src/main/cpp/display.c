// SPDX-License-Identifier: MIT
// A single submission thread owns all Vulkan objects. Input is Android RGBA_8888.
#ifdef __ANDROID__
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/bitmap.h>
#include <android/native_window_jni.h>
#include <jni.h>
#endif
#include <vulkan/vulkan.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    VkInstance instance;
    VkSurfaceKHR surface;
    VkPhysicalDevice gpu;
    VkDevice device;
    VkQueue queue;
    VkSwapchainKHR swap;
    VkExtent2D size;
    VkImage *images;
    VkCommandPool pool;
    VkCommandBuffer cmd;
    VkSemaphore acquired, *ready;
    uint32_t imageCount;
    VkBuffer upload;
    VkImage src;
    VkDeviceMemory host, local;
    void *mapped;
    uint32_t w, h;
    VkFilter filter;
} Viewer;

#define CHECK(x) do { if ((x) != VK_SUCCESS) return false; } while (0)
#define INIT(type) .sType = VK_STRUCTURE_TYPE_##type

static void clear_source(Viewer *v) {
    if (v->mapped) vkUnmapMemory(v->device, v->host);
    vkDestroyBuffer(v->device, v->upload, NULL);
    vkDestroyImage(v->device, v->src, NULL);
    vkFreeMemory(v->device, v->host, NULL);
    vkFreeMemory(v->device, v->local, NULL);
    v->upload = VK_NULL_HANDLE;
    v->src = VK_NULL_HANDLE;
    v->host = v->local = VK_NULL_HANDLE;
    v->mapped = NULL;
    v->w = v->h = 0;
}

static void release_viewer(Viewer *v) {
    if (!v) return;
    if (v->device) {
        vkDeviceWaitIdle(v->device);
        clear_source(v);
        vkDestroySemaphore(v->device, v->acquired, NULL);
        for (uint32_t i=0; i<v->imageCount; ++i)
            vkDestroySemaphore(v->device, v->ready[i], NULL);
        vkDestroyCommandPool(v->device, v->pool, NULL);
        vkDestroySwapchainKHR(v->device, v->swap, NULL);
        vkDestroyDevice(v->device, NULL);
    }
    free(v->ready);
    free(v->images);
    if (v->surface) vkDestroySurfaceKHR(v->instance, v->surface, NULL);
    if (v->instance) vkDestroyInstance(v->instance, NULL);
    free(v);
}

static uint32_t bound(uint32_t n, uint32_t low, uint32_t high) {
    return n < low ? low : n > high ? high : n;
}

static bool init_viewer(Viewer *v, void *window, uint32_t width, uint32_t height) {
    const char *extensions[] = { VK_KHR_SURFACE_EXTENSION_NAME,
#ifdef __ANDROID__
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME
#else
        VK_EXT_HEADLESS_SURFACE_EXTENSION_NAME
#endif
    };
    VkInstanceCreateInfo instance = {INIT(INSTANCE_CREATE_INFO),
        .enabledExtensionCount=2, .ppEnabledExtensionNames=extensions};
    CHECK(vkCreateInstance(&instance, NULL, &v->instance));
#ifdef __ANDROID__
    VkAndroidSurfaceCreateInfoKHR surface = {INIT(ANDROID_SURFACE_CREATE_INFO_KHR), .window=window};
    CHECK(vkCreateAndroidSurfaceKHR(v->instance, &surface, NULL, &v->surface));
#else
    (void)window;
    PFN_vkCreateHeadlessSurfaceEXT create = (PFN_vkCreateHeadlessSurfaceEXT)
        vkGetInstanceProcAddr(v->instance, "vkCreateHeadlessSurfaceEXT");
    if (!create) return false;
    VkHeadlessSurfaceCreateInfoEXT surface = {INIT(HEADLESS_SURFACE_CREATE_INFO_EXT)};
    CHECK(create(v->instance, &surface, NULL, &v->surface));
#endif
    VkPhysicalDevice gpus[16];
    uint32_t count = 16, family = 0;
    CHECK(vkEnumeratePhysicalDevices(v->instance, &count, gpus));
    for (uint32_t i = 0; i < count && !v->gpu; i++) {
        VkPhysicalDeviceProperties info;
        vkGetPhysicalDeviceProperties(gpus[i], &info);
#ifdef __ANDROID__
        if (info.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) continue;
#endif
        VkQueueFamilyProperties props[64];
        uint32_t n = 64;
        vkGetPhysicalDeviceQueueFamilyProperties(gpus[i], &n, props);
        for (uint32_t q = 0; q < n; q++) {
            VkBool32 present = VK_FALSE;
            if (vkGetPhysicalDeviceSurfaceSupportKHR(gpus[i], q, v->surface, &present) == VK_SUCCESS
                    && present && (props[q].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
                family = q;
                v->gpu = gpus[i];
                break;
            }
        }
    }
    if (!v->gpu) return false;
    float priority = 1.f;
    const char *swap = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceQueueCreateInfo queue = {INIT(DEVICE_QUEUE_CREATE_INFO), .queueFamilyIndex=family,
        .queueCount=1, .pQueuePriorities=&priority};
    VkDeviceCreateInfo device = {INIT(DEVICE_CREATE_INFO), .queueCreateInfoCount=1,
        .pQueueCreateInfos=&queue, .enabledExtensionCount=1, .ppEnabledExtensionNames=&swap};
    CHECK(vkCreateDevice(v->gpu, &device, NULL, &v->device));
    vkGetDeviceQueue(v->device, family, 0, &v->queue);
    VkSurfaceCapabilitiesKHR caps;
    CHECK(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(v->gpu, v->surface, &caps));
    if (!(caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) return false;
    VkSurfaceFormatKHR formats[64], target = {0};
    count = 64;
    CHECK(vkGetPhysicalDeviceSurfaceFormatsKHR(v->gpu, v->surface, &count, formats));
    for (uint32_t i = 0; i < count; i++) {
        VkFormat fmt = formats[i].format;
        if (fmt != VK_FORMAT_R8G8B8A8_UNORM && fmt != VK_FORMAT_B8G8R8A8_UNORM) continue;
        VkFormatProperties p;
        vkGetPhysicalDeviceFormatProperties(v->gpu, fmt, &p);
        if (p.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_DST_BIT) { target = formats[i]; break; }
    }
    if (!target.format) return false;
    VkFormatProperties src;
    vkGetPhysicalDeviceFormatProperties(v->gpu, VK_FORMAT_R8G8B8A8_UNORM, &src);
    if (!(src.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT)) return false;
    v->filter = (src.optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT)
        ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    v->size = caps.currentExtent;
    if (v->size.width == UINT32_MAX) {
        v->size.width = bound(width, caps.minImageExtent.width, caps.maxImageExtent.width);
        v->size.height = bound(height, caps.minImageExtent.height, caps.maxImageExtent.height);
    }
    if (!v->size.width || !v->size.height) return false;
    uint32_t desired = caps.minImageCount+1;
    if (caps.maxImageCount && desired > caps.maxImageCount) desired = caps.maxImageCount;
    VkSwapchainCreateInfoKHR sc = {INIT(SWAPCHAIN_CREATE_INFO_KHR),
        .surface=v->surface, .minImageCount=desired, .imageFormat=target.format,
        .imageColorSpace=target.colorSpace, .imageExtent=v->size, .imageArrayLayers=1,
        .imageUsage=VK_IMAGE_USAGE_TRANSFER_DST_BIT, .imageSharingMode=VK_SHARING_MODE_EXCLUSIVE,
        .preTransform=(caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform,
        .compositeAlpha=caps.supportedCompositeAlpha & (0u - caps.supportedCompositeAlpha),
        .presentMode=VK_PRESENT_MODE_FIFO_KHR, .clipped=VK_TRUE};
#ifdef VIEWER_TEST_READBACK
    sc.imageUsage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
#endif
    CHECK(vkCreateSwapchainKHR(v->device, &sc, NULL, &v->swap));
    CHECK(vkGetSwapchainImagesKHR(v->device, v->swap, &count, NULL));
    if (!count || !(v->images = calloc(count, sizeof(VkImage)))) return false;
    CHECK(vkGetSwapchainImagesKHR(v->device, v->swap, &count, v->images));
    VkCommandPoolCreateInfo pool = {INIT(COMMAND_POOL_CREATE_INFO),
        .flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex=family};
    CHECK(vkCreateCommandPool(v->device, &pool, NULL, &v->pool));
    VkCommandBufferAllocateInfo cmds = {INIT(COMMAND_BUFFER_ALLOCATE_INFO),
        .commandPool=v->pool, .level=VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount=1};
    CHECK(vkAllocateCommandBuffers(v->device, &cmds, &v->cmd));
    VkSemaphoreCreateInfo sem = {INIT(SEMAPHORE_CREATE_INFO)};
    CHECK(vkCreateSemaphore(v->device, &sem, NULL, &v->acquired));
    // Reacquiring the matching swapchain image permits reuse of the present semaphore.
    v->ready = calloc(count, sizeof(*v->ready));
    if (!v->ready) return false;
    for (uint32_t i=0; i<count; ++i) {
        CHECK(vkCreateSemaphore(v->device, &sem, NULL, &v->ready[i]));
        ++v->imageCount;
    }
    return true;
}

static bool allocate(Viewer *v, VkMemoryRequirements req, VkMemoryPropertyFlags required,
                     VkDeviceMemory *out) {
    VkPhysicalDeviceMemoryProperties m;
    vkGetPhysicalDeviceMemoryProperties(v->gpu, &m);
    for (uint32_t i = 0; i < m.memoryTypeCount; i++) {
        if (!(req.memoryTypeBits & (1u<<i)) ||
            (m.memoryTypes[i].propertyFlags & required) != required) continue;
        VkMemoryAllocateInfo alloc = {INIT(MEMORY_ALLOCATE_INFO),
            .allocationSize=req.size, .memoryTypeIndex=i};
        if (vkAllocateMemory(v->device, &alloc, NULL, out) == VK_SUCCESS) return true;
    }
    return false;
}

static bool resize(Viewer *v, uint32_t w, uint32_t h) {
    if (!w || !h || w>4096 || h>4096 || w*h>8388608u) return false;
    if (v->w==w && v->h==h) return true;
    clear_source(v);
    VkMemoryRequirements req;
    VkBufferCreateInfo buf = {INIT(BUFFER_CREATE_INFO), .size=w*h*4,
        .usage=VK_BUFFER_USAGE_TRANSFER_SRC_BIT, .sharingMode=VK_SHARING_MODE_EXCLUSIVE};
#ifdef VIEWER_TEST_READBACK
    buf.usage |= VK_BUFFER_USAGE_TRANSFER_DST_BIT;
#endif
    CHECK(vkCreateBuffer(v->device, &buf, NULL, &v->upload));
    vkGetBufferMemoryRequirements(v->device, v->upload, &req);
    if (!allocate(v, req, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                  &v->host)) return false;
    CHECK(vkBindBufferMemory(v->device, v->upload, v->host, 0));
    CHECK(vkMapMemory(v->device, v->host, 0, VK_WHOLE_SIZE, 0, &v->mapped));
    VkImageCreateInfo image = {INIT(IMAGE_CREATE_INFO), .imageType=VK_IMAGE_TYPE_2D,
        .format=VK_FORMAT_R8G8B8A8_UNORM, .extent={w,h,1}, .mipLevels=1, .arrayLayers=1,
        .samples=VK_SAMPLE_COUNT_1_BIT, .tiling=VK_IMAGE_TILING_OPTIMAL,
        .usage=VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        .sharingMode=VK_SHARING_MODE_EXCLUSIVE, .initialLayout=VK_IMAGE_LAYOUT_UNDEFINED};
    CHECK(vkCreateImage(v->device, &image, NULL, &v->src));
    vkGetImageMemoryRequirements(v->device, v->src, &req);
    if (!allocate(v, req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, &v->local)) return false;
    CHECK(vkBindImageMemory(v->device, v->src, v->local, 0));
    v->w=w; v->h=h;
    return true;
}

static const VkImageSubresourceRange color = {VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1};

static void barrier(Viewer *v, VkImage image, VkImageLayout before, VkImageLayout after) {
    VkImageMemoryBarrier b = {INIT(IMAGE_MEMORY_BARRIER), .oldLayout=before, .newLayout=after,
        .srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED,
        .srcAccessMask=before==VK_IMAGE_LAYOUT_UNDEFINED ? 0 :
            before==VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL ? VK_ACCESS_TRANSFER_READ_BIT : VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask=after==VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ? VK_ACCESS_TRANSFER_WRITE_BIT :
            after==VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL ? VK_ACCESS_TRANSFER_READ_BIT : 0,
        .image=image, .subresourceRange=color};
    vkCmdPipelineBarrier(v->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
        after==VK_IMAGE_LAYOUT_PRESENT_SRC_KHR ? VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT :
        VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0,NULL, 0,NULL, 1,&b);
}

static bool present(Viewer *v) {
    uint32_t index;
    VkResult r = vkAcquireNextImageKHR(v->device, v->swap, 500000000, v->acquired,
                                       VK_NULL_HANDLE, &index);
    if (r!=VK_SUCCESS && r!=VK_SUBOPTIMAL_KHR) return false;
    VkImage out = v->images[index];
    CHECK(vkResetCommandBuffer(v->cmd, 0));
    VkCommandBufferBeginInfo begin = {INIT(COMMAND_BUFFER_BEGIN_INFO),
        .flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    CHECK(vkBeginCommandBuffer(v->cmd, &begin));
    const VkImageLayout dest = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    const VkImageLayout source = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    barrier(v, v->src, VK_IMAGE_LAYOUT_UNDEFINED, dest);
    VkBufferImageCopy copy = {.imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,0,0,1},
        .imageExtent={v->w,v->h,1}};
    vkCmdCopyBufferToImage(v->cmd, v->upload, v->src, dest, 1, &copy);
    barrier(v, v->src, dest, source);

    barrier(v, out, VK_IMAGE_LAYOUT_UNDEFINED, dest);
    const VkClearColorValue black = {.float32={0.f,0.f,0.f,1.f}};
    vkCmdClearColorImage(v->cmd, out, dest, &black, 1, &color);
    barrier(v, out, dest, dest);
    int32_t w = v->size.width, h = v->size.height, x=0, y=0;
    if ((uint64_t)w*v->h > (uint64_t)h*v->w) {
        int32_t fit = bound((uint64_t)h*v->w/v->h, 1, w);
        x=(w-fit)/2; w=fit;
    } else {
        int32_t fit = bound((uint64_t)w*v->h/v->w, 1, h);
        y=(h-fit)/2; h=fit;
    }
    VkImageBlit blit = {.srcSubresource=copy.imageSubresource, .dstSubresource=copy.imageSubresource,
        .srcOffsets={{0,0,0},{(int32_t)v->w,(int32_t)v->h,1}}, .dstOffsets={{x,y,0},{x+w,y+h,1}}};
    vkCmdBlitImage(v->cmd, v->src, source, out, dest, 1, &blit, v->filter);
#ifdef VIEWER_TEST_READBACK
    // The desktop test reuses the staging buffer after the upload has completed.
    barrier(v, out, dest, source);
    VkBufferImageCopy sample[2] = {
        {.imageSubresource=copy.imageSubresource, .imageExtent={1,1,1}},
        {.imageSubresource=copy.imageSubresource, .imageExtent={1,1,1}, .bufferOffset=4,
         .imageOffset={(int32_t)v->size.width/2,(int32_t)v->size.height/2,0}}
    };
    vkCmdCopyImageToBuffer(v->cmd, out, source, v->upload, 2, sample);
    barrier(v, out, source, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
#else
    barrier(v, out, dest, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
#endif
    CHECK(vkEndCommandBuffer(v->cmd));
    const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    VkSubmitInfo sub = {INIT(SUBMIT_INFO), .waitSemaphoreCount=1, .pWaitSemaphores=&v->acquired,
        .pWaitDstStageMask=&stage, .commandBufferCount=1, .pCommandBuffers=&v->cmd,
        .signalSemaphoreCount=1, .pSignalSemaphores=&v->ready[index]};
    CHECK(vkQueueSubmit(v->queue, 1, &sub, VK_NULL_HANDLE));
    VkPresentInfoKHR show = {INIT(PRESENT_INFO_KHR), .waitSemaphoreCount=1,
        .pWaitSemaphores=&v->ready[index], .swapchainCount=1, .pSwapchains=&v->swap, .pImageIndices=&index};
    r = vkQueuePresentKHR(v->queue, &show);
    // One frame in flight. Never wait for the GPU on the UI or the RFB thread.
    CHECK(vkQueueWaitIdle(v->queue));
    return r==VK_SUCCESS || r==VK_SUBOPTIMAL_KHR;
}

#ifdef __ANDROID__
#define JMETHOD(name) Java_org_gptenv_pockettwin_VulkanDisplay_##name

JNIEXPORT jlong JNICALL JMETHOD(create)(JNIEnv *env, jclass cls, jobject surface, jint w, jint h) {
    (void)cls;
    ANativeWindow *window = ANativeWindow_fromSurface(env,surface);
    if (!window) return 0;
    Viewer *v = calloc(1,sizeof(*v));
    if (v && !init_viewer(v, window, w, h)) { release_viewer(v); v=NULL; }
    ANativeWindow_release(window);
    return (jlong)(intptr_t)v;
}

JNIEXPORT jboolean JNICALL JMETHOD(stage)(JNIEnv *env, jclass cls, jlong ptr, jobject bitmap) {
    (void)cls;
    Viewer *v = (Viewer *)(intptr_t)ptr;
    AndroidBitmapInfo info;
    if (!v || AndroidBitmap_getInfo(env,bitmap,&info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || !resize(v,info.width,info.height) ||
        info.stride < info.width*4) return JNI_FALSE;
    void *bytes=NULL;
    if (AndroidBitmap_lockPixels(env,bitmap,&bytes) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    for (uint32_t i=0; i<info.height; i++)
        memcpy((char *)v->mapped+(size_t)i*info.width*4, (char *)bytes+(size_t)i*info.stride, info.width*4);
    return AndroidBitmap_unlockPixels(env,bitmap)==ANDROID_BITMAP_RESULT_SUCCESS;
}

JNIEXPORT jboolean JNICALL JMETHOD(render)(JNIEnv *env, jclass cls, jlong ptr) {
    (void)env; (void)cls;
    return ptr && present((Viewer *)(intptr_t)ptr);
}

JNIEXPORT void JNICALL JMETHOD(destroy)(JNIEnv *env, jclass cls, jlong ptr) {
    (void)env; (void)cls;
    release_viewer((Viewer *)(intptr_t)ptr);
}
#endif

#ifdef __ANDROID__
JNIEXPORT jboolean JNICALL
Java_org_gptenv_pockettwin_Rfb_blitNative(JNIEnv *env, jclass cls, jobject bitmap,
        jbyteArray rgb, jint x, jint y, jint w, jint h) {
    (void) cls;
    AndroidBitmapInfo info;
    if (!bitmap || !rgb || x < 0 || y < 0 || w <= 0 || h <= 0 ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        (uint64_t)x + w > info.width || (uint64_t)y + h > info.height ||
        (uint64_t)w * h * 4 > (uint64_t)(*env)->GetArrayLength(env, rgb)) return JNI_FALSE;
    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    jbyte *data = (*env)->GetPrimitiveArrayCritical(env, rgb, NULL);
    if (!data) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return JNI_FALSE;
    }
    /* QEMU sends B,G,R,unused little-endian pixels; Android needs R,G,B,A. */
    const uint32_t *src = (const uint32_t *)data;
    for (int row = 0; row < h; ++row) {
        uint32_t *dst = (uint32_t *)((uint8_t *)pixels + (size_t)(y+row)*info.stride) + x;
        for (int col = 0; col < w; ++col) {
            uint32_t p = src[(size_t)row*w + col];
            dst[col] = 0xff000000u | ((p & 0xffu) << 16) | (p & 0xff00u) | ((p >> 16) & 0xffu);
        }
    }
    (*env)->ReleasePrimitiveArrayCritical(env, rgb, data, JNI_ABORT);
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

#endif
