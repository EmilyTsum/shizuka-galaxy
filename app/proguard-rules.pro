# Keep app_process entry points invoked by module/service.sh and module/system/bin/shizuka.
-keep class dev.shizuka.galaxy.root.HelperMain {
    public static void main(java.lang.String[]);
}
-keep class dev.shizuka.galaxy.cli.CliMain {
    public static void main(java.lang.String[]);
}

# Inflated dynamically via XML (res/xml/level_bar.xml).
-keep class dev.oneuiproject.oneui.preference.SeekBarPreferencePro {
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <init>(android.content.Context, android.util.AttributeSet, int, int);
}

# Looked up by name via Intent extras in SubActivity.
-keepclassmembers enum dev.shizuka.galaxy.ui.Screen {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# On-device Bluetooth.apk patching (smali / baksmali / dexlib2 / ANTLR runtime).
-keep class com.android.tools.smali.** { *; }
-keep class org.antlr.runtime.** { *; }
-dontwarn com.android.tools.smali.**
-dontwarn org.antlr.runtime.**
