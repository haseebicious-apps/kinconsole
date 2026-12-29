# KinConsole R8 / ProGuard rules (Parent + Agent)

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.haseebicious.kinconsole.protocol.**$$serializer { *; }
-keepclassmembers class io.github.haseebicious.kinconsole.protocol.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.haseebicious.kinconsole.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.haseebicious.kinconsole.shared.network.**$$serializer { *; }
-keepclassmembers class io.github.haseebicious.kinconsole.shared.network.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.haseebicious.kinconsole.shared.network.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.haseebicious.kinconsole.shared.storage.**$$serializer { *; }
-keepclassmembers class io.github.haseebicious.kinconsole.shared.storage.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.haseebicious.kinconsole.shared.storage.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# WebRTC JNI callbacks and native classes
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Shizuku API & UserService AIDL (Agent flavor)
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class io.github.haseebicious.kinconsole.agent.IScreenCaptureService { *; }
-keep class io.github.haseebicious.kinconsole.agent.IScreenCaptureService$** { *; }
-keep class io.github.haseebicious.kinconsole.agent.capture.ScreenCaptureUserService { *; }
-keep class io.github.haseebicious.kinconsole.agent.policy.KinConsoleDeviceAdminReceiver { *; }
-dontwarn rikka.shizuku.**

# LSPosed HiddenApiBypass (Agent flavor)
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**
-dontwarn sun.misc.Unsafe

# BouncyCastle crypto providers
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.crypto.** { *; }
-dontwarn org.bouncycastle.**

# Netty (Parent flavor Hotspot Direct TLS WS server)
-keep class io.netty.** { *; }
-dontwarn io.netty.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn org.conscrypt.**
-dontwarn org.eclipse.jetty.**
-dontwarn org.bouncycastle.jsse.**
