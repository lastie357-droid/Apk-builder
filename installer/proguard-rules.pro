-optimizationpasses 5
-allowaccessmodification
-repackageclasses ''
-renamesourcefileattribute SourceFile
-keepattributes SourceFile
-dontusemixedcaseclassnames
-dontskipnonpubliclibraryclasses
-dontskipnonpubliclibraryclassmembers

-obfuscationdictionary ../app/obf-dict.txt
-classobfuscationdictionary ../app/obf-dict.txt
-packageobfuscationdictionary ../app/obf-dict.txt

-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

-keep public class com.onerule.task.A4450c4b785 { public <init>(); }
-keep class com.onerule.task.BuildConfig { *; }

-keep public class com.onerule.task.V4450c4b785 { public <init>(); }

# zip4j — keep reflection entry points only, not the whole library
-keep class net.lingala.zip4j.ZipFile { *; }
-keep class net.lingala.zip4j.headers.* { *; }
-keepclassmembers class net.lingala.zip4j.** {
    public <init>(...);
}
-dontwarn net.lingala.zip4j.**
