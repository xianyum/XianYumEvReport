# WebView 注入的 JS 桥接方法不能被混淆/裁剪
-keepattributes JavascriptInterface
-keepclassmembers class cn.xianyum.evreport.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
