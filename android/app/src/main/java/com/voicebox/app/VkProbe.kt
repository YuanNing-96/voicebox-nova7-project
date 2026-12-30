package com.voicebox.app

/** JNI bridge to the native Vulkan availability probe (libvkprobe.so). */
object VkProbe {
    init {
        System.loadLibrary("vkprobe")
    }

    external fun run(): String
}
