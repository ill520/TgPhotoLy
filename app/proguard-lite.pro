# 简洁版只裁掉支持库里没有用到的代码，让安装包更小。
# 不改名、不做优化，应用自己的代码全部原样保留，出错记录里的位置仍然准确。
-dontobfuscate
-dontoptimize
-keep class com.local.tgphotosync.** { *; }
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
