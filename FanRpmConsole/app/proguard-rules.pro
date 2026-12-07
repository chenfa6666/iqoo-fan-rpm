# 保留 Xposed 入口，防止混淆
-keep class com.littlesauce.fanrpm.** { *; }
-keep class de.robv.android.xposed.** { *; }
-dontwarn de.robv.android.xposed.**
