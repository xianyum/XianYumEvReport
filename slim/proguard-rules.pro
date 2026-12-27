# WebView 注入的 JS 桥接方法不能被混淆/裁剪
-keepattributes JavascriptInterface
-keepclassmembers class cn.xianyum.evreport.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}

# BouncyCastle 构建 ADB TLS 握手用的自签名证书（仅显式传入 provider，不全局注册）
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
