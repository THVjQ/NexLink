# R8 obfuscation is on for release builds (Play flagged 1% obfuscation on 2.6.4).
# NexLink's own code uses no reflection; Android components, views and view binding are
# kept by AGP's generated rules. Only the libraries below need help.

# Keep crash stack traces readable once deobfuscated with the uploaded mapping.txt.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# android-smsmms (Klinker) bundles a copy of AOSP's MMS stack and reaches parts of it,
# and hidden framework classes, by reflection.
-keep class com.klinker.android.send_message.** { *; }
-keep class com.android.mms.** { *; }
-keep class com.google.android.mms.** { *; }
-keep class android.support.v7.mms.** { *; }
-dontwarn com.klinker.android.**
-dontwarn com.android.mms.**
-dontwarn com.google.android.mms.**
-dontwarn android.support.v7.mms.**
-dontwarn android.net.**
-dontwarn android.telephony.**

# ZXing / Tink (security-crypto) reference optional classes that aren't on the classpath.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
