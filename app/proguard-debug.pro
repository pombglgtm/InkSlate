# Shrink unreachable dependency code only. Retain application breakpoints and local variables.
-dontobfuscate
-dontoptimize
-keep class com.inkslate.** { *; }
-keep interface com.inkslate.** { *; }
-keepattributes SourceFile,LineNumberTable,LocalVariableTable,LocalVariableTypeTable,MethodParameters,SourceDebugExtension
