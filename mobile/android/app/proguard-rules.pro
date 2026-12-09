# Preserve stack trace line numbers while anonymizing source file names
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# AMap 3D Map, Location, and Search SDK (uses JNI & reflection across com.amap.*, com.autonavi.*, com.loc.*)
-keep class com.amap.** { *; }
-keep class com.autonavi.** { *; }
-keep class com.loc.** { *; }
-keep class com.efs.** { *; }
-keep class com.umeng.** { *; }
-dontwarn com.amap.**
-dontwarn com.autonavi.**
-dontwarn com.loc.**
-dontwarn com.efs.**
-dontwarn com.umeng.**

# Room entities, DAOs, and generated database implementation
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }

# OkHttp optional platform TLS providers
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
