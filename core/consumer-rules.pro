# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in core/consumer-rules.pro
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Keep native methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# JNI bridge callbacks use FindClass/GetMethodID with these exact names.
-keep class com.suanran.dreambox.core.bridge.** { *; }

# JNI in lib/native/rust/src/jni/mod.rs resolves these exact symbols.
-keep class kotlin.Unit {
    public static final kotlin.Unit INSTANCE;
}
-keep,allowoptimization interface kotlinx.coroutines.CompletableDeferred {
    boolean complete(java.lang.Object);
    boolean completeExceptionally(java.lang.Throwable);
}

# 功能包桥契约（DreamBox packs）：包内 plugins.dex 按全类名引用宿主接口，
# R8 改名或裁剪都会让所有功能包在运行时链接失败。此前只存在于
# app/proguard/proguard-rules.keep，core 被其它应用复用时契约类会被改名，
# 故随 core 的 consumer rules 一并发布（C-30）。
-keep class com.suanran.dreambox.core.pack.** { *; }
-keep class com.suanran.dreambox.presentation.pack.** { *; }

# 桥签名里出现的类型也要 keep：-keep class 只保住类自身的名字与成员，
# 签名引用的类型仍会被 R8 改名/repackage（功能包按原名实现的
# init(Context, Function3) 与宿主接口对不上 → AbstractMethodError）。
-keep class kotlin.jvm.functions.** { *; }
-keep class kotlin.Unit { *; }
