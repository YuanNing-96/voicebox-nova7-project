// Vulkan availability probe for the VoiceBox app (Android app context).
// Verifies: instance -> physical devices -> logical device -> queue ->
// command buffer -> real GPU command (vkCmdFillBuffer) -> host readback.
#include <jni.h>
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <string.h>
#include <stdarg.h>

static char g_buf[8192];
static int g_len = 0;

static void out(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(g_buf + g_len, sizeof(g_buf) - g_len, fmt, ap);
    va_end(ap);
    if (n > 0) g_len += n;
    if (g_len > (int)sizeof(g_buf) - 1) g_len = (int)sizeof(g_buf) - 1;
}

JNIEXPORT jstring JNICALL Java_com_voicebox_app_VkProbe_run(JNIEnv *env, jclass cls) {
    g_len = 0;
    g_buf[0] = 0;

    VkApplicationInfo ai;
    memset(&ai, 0, sizeof(ai));
    ai.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    ai.pApplicationName = "vkprobe";
    ai.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &ai;

    VkInstance inst = VK_NULL_HANDLE;
    VkResult r = vkCreateInstance(&ici, NULL, &inst);
    out("vkCreateInstance rc=%d\n", r);
    if (r != VK_SUCCESS) {
        out("INSTANCE_FAIL\n");
        return (*env)->NewStringUTF(env, g_buf);
    }

    uint32_t n = 0;
    r = vkEnumeratePhysicalDevices(inst, &n, NULL);
    out("vkEnumeratePhysicalDevices rc=%d count=%u\n", r, n);
    if (n == 0) {
        out("NO_VULKAN_DEVICE\n");
        vkDestroyInstance(inst, NULL);
        return (*env)->NewStringUTF(env, g_buf);
    }
    if (n > 8) n = 8;
    VkPhysicalDevice devs[8];
    vkEnumeratePhysicalDevices(inst, &n, devs);

    for (uint32_t d = 0; d < n; d++) {
        VkPhysicalDeviceProperties p;
        vkGetPhysicalDeviceProperties(devs[d], &p);
        out("device[%u]=%s type=%d api=%u.%u.%u driver=0x%x vendor=0x%x\n", d, p.deviceName,
            p.deviceType, VK_VERSION_MAJOR(p.apiVersion), VK_VERSION_MINOR(p.apiVersion),
            VK_VERSION_PATCH(p.apiVersion), p.driverVersion, p.vendorID);
    }

    {
        VkPhysicalDevice phys0 = devs[0];
        uint32_t en = 0;
        vkEnumerateDeviceExtensionProperties(phys0, NULL, &en, NULL);
        VkExtensionProperties exts[256];
        if (en > 256) en = 256;
        vkEnumerateDeviceExtensionProperties(phys0, NULL, &en, exts);
        const char* interesting[] = {"timeline", "synchronization", "buffer_device_address", "shader_float16", "float16", "storage", "subgroup", "externally_synchronized", "descriptor_indexing", "8bit", "16bit", "variable_pointers", "push_descriptor", "maintenance4", "cooperative", "shader_int8", "shader_int64", NULL};
        out("device_extensions total=%u\n", en);
        for (uint32_t i = 0; i < en; i++) {
            for (int k = 0; interesting[k]; k++) {
                if (strstr(exts[i].extensionName, interesting[k])) {
                    out("  ext: %s\n", exts[i].extensionName);
                    break;
                }
            }
        }
    }

    VkPhysicalDevice phys = devs[0];
    uint32_t qn = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(phys, &qn, NULL);
    VkQueueFamilyProperties qf[16];
    if (qn > 16) qn = 16;
    vkGetPhysicalDeviceQueueFamilyProperties(phys, &qn, qf);
    int qi = -1;
    for (uint32_t i = 0; i < qn; i++) {
        out("queue[%u] flags=0x%x count=%u\n", i, qf[i].queueFlags, qf[i].queueCount);
        if ((qf[i].queueFlags & VK_QUEUE_COMPUTE_BIT) && qi < 0) qi = (int)i;
    }
    out("computeQueueFamily=%d\n", qi);
    if (qi < 0) {
        out("NO_COMPUTE_QUEUE\n");
        vkDestroyInstance(inst, NULL);
        return (*env)->NewStringUTF(env, g_buf);
    }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci;
    memset(&qci, 0, sizeof(qci));
    qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qci.queueFamilyIndex = (uint32_t)qi;
    qci.queueCount = 1;
    qci.pQueuePriorities = &prio;
    VkDeviceCreateInfo dci;
    memset(&dci, 0, sizeof(dci));
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;

    VkDevice dev = VK_NULL_HANDLE;
    r = vkCreateDevice(phys, &dci, NULL, &dev);
    out("vkCreateDevice rc=%d\n", r);
    if (r != VK_SUCCESS) {
        out("DEVICE_CREATE_FAIL\n");
        vkDestroyInstance(inst, NULL);
        return (*env)->NewStringUTF(env, g_buf);
    }

    VkQueue q = VK_NULL_HANDLE;
    vkGetDeviceQueue(dev, (uint32_t)qi, 0, &q);

    VkCommandPoolCreateInfo pci;
    memset(&pci, 0, sizeof(pci));
    pci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    pci.queueFamilyIndex = (uint32_t)qi;
    VkCommandPool pool = VK_NULL_HANDLE;
    r = vkCreateCommandPool(dev, &pci, NULL, &pool);
    out("vkCreateCommandPool rc=%d\n", r);

    VkCommandBuffer cb = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cai;
    memset(&cai, 0, sizeof(cai));
    cai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cai.commandPool = pool;
    cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cai.commandBufferCount = 1;
    r = vkAllocateCommandBuffers(dev, &cai, &cb);
    out("vkAllocateCommandBuffers rc=%d\n", r);

    VkBufferCreateInfo bci;
    memset(&bci, 0, sizeof(bci));
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = 256;
    bci.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    VkBuffer buf = VK_NULL_HANDLE;
    r = vkCreateBuffer(dev, &bci, NULL, &buf);
    out("vkCreateBuffer rc=%d\n", r);

    VkMemoryRequirements mr;
    vkGetBufferMemoryRequirements(dev, buf, &mr);
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(phys, &mp);
    uint32_t mt = UINT32_MAX;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
        VkMemoryPropertyFlags need = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        if ((mr.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & need) == need) {
            mt = i;
            break;
        }
    }
    out("memoryType=%u\n", mt);
    if (mt == UINT32_MAX) {
        out("NO_HOST_VISIBLE_MEMORY\n");
        vkDestroyInstance(inst, NULL);
        return (*env)->NewStringUTF(env, g_buf);
    }
    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = mr.size;
    mai.memoryTypeIndex = mt;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    r = vkAllocateMemory(dev, &mai, NULL, &mem);
    out("vkAllocateMemory rc=%d\n", r);
    if (r != VK_SUCCESS) {
        vkDestroyInstance(inst, NULL);
        return (*env)->NewStringUTF(env, g_buf);
    }
    r = vkBindBufferMemory(dev, buf, mem, 0);
    out("vkBindBufferMemory rc=%d\n", r);

    VkCommandBufferBeginInfo bi;
    memset(&bi, 0, sizeof(bi));
    bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    r = vkBeginCommandBuffer(cb, &bi);
    out("vkBeginCommandBuffer rc=%d\n", r);
    vkCmdFillBuffer(cb, buf, 0, 256, 0xC0FFEE11u);
    r = vkEndCommandBuffer(cb);
    out("vkEndCommandBuffer rc=%d\n", r);

    VkSubmitInfo si;
    memset(&si, 0, sizeof(si));
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cb;
    r = vkQueueSubmit(q, 1, &si, VK_NULL_HANDLE);
    out("vkQueueSubmit rc=%d\n", r);
    r = vkQueueWaitIdle(q);
    out("vkQueueWaitIdle rc=%d\n", r);

    void *ptr = NULL;
    r = vkMapMemory(dev, mem, 0, 256, 0, &ptr);
    out("vkMapMemory rc=%d\n", r);
    if (r == VK_SUCCESS && ptr) {
        unsigned int first = *(unsigned int *)ptr;
        out("readback=0x%08x expect=0xc0ffee11 -> %s\n", first,
            first == 0xC0FFEE11u ? "COMPUTE_OK" : "MISMATCH");
        vkUnmapMemory(dev, mem);
    }

    vkDestroyDevice(dev, NULL);
    vkDestroyInstance(inst, NULL);
    out("VKPROBE_DONE\n");
    return (*env)->NewStringUTF(env, g_buf);
}
