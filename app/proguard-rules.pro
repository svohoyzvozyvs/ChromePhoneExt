# Keep libxposed module entry class and its constructors (loaded reflectively via META-INF/xposed/java_init.list)
-keep class com.wupan.chromephoneext.xposed.ChromePhoneExtModule {
    public <init>(...);
    *;
}

# Keep dynamic proxy class and delegate field name for cross-classloader hot-reload unwrapping
-keep class com.wupan.chromephoneext.xposed.PhoneToolbarConsumerProxy {
    public java.lang.Object delegate;
}

# Keep libxposed service provider referenced in AndroidManifest.xml
-keep class io.github.libxposed.service.XposedProvider { *; }
-dontwarn io.github.libxposed.api.**
