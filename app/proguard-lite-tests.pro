# 只用于调试包：测试代码会用到应用本身没有用到的库方法，这里保留下来。正式包不使用本文件。
-keep class kotlin.** { *; }
-keep class androidx.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn **
