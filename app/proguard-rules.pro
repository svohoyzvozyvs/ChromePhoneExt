# Keep libxposed module entry class and its constructors (loaded reflectively via META-INF/xposed/java_init.list)
-keep class com.wupan.chromephoneext.xposed.ChromePhoneExtModule {
    public <init>(...);
    *;
}

# Keep libxposed service provider referenced in AndroidManifest.xml
-keep class io.github.libxposed.service.XposedProvider { *; }
-dontwarn io.github.libxposed.api.**
