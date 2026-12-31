package org.agentos.nshgenui

internal object NshNativeCompiler {
    init {
        System.loadLibrary("taku_nsh_compiler")
    }

    @JvmStatic
    external fun nativeBundleProject(
        projectDir: String,
        entryRelPath: String,
        appInfoJson: String,
        minify: Boolean,
    ): String

    @JvmStatic
    external fun nativeCompileModule(
        name: String,
        source: String,
    ): String

    @JvmStatic
    external fun nativeDescribeCapabilities(): String
}
