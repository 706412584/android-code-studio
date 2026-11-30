# ACS 精简打包的保留规则。只追加到工程已有规则之后，不替换。
# 应用内「精简打包」与命令行 -I gradle/acs-slim.init.gradle 都会读取本文件。
#
# 用法（工程根目录）：
#   仅压缩，不混淆：
#     gradlew --init-script gradle/acs-slim.init.gradle -Pacs.slim.module=:app -Pacs.slim.variant=release -Pacs.slim.mode=shrink assembleRelease
#   压缩并混淆：
#     gradlew --init-script gradle/acs-slim.init.gradle -Pacs.slim.module=:app -Pacs.slim.variant=release -Pacs.slim.mode=obfuscate assembleRelease
#
# Manifest 组件、布局里的自定义 View、native 方法名、Parcelable、枚举等由
# proguard-android-optimize.txt 与 AGP 自动生成的规则保留；库自带的规则
# （androidx.startup、WorkManager、Firebase 等自动初始化组件）也会被 R8 读取。
# 下面三类情况裁剪器看不到引用链，需要自己补规则：

# 1) 反射：只通过字符串或注解被引用的类。
#-keep class com.example.app.MyModel { *; }

# 2) JNI：默认规则只保留 native 方法的名字。没有被 Java 代码调用的 native 方法，
#    以及被 native 代码按名字访问的字段和非 native 方法都会被裁掉，需要显式保留。
#-keep class com.example.app.NativeBridge {
#    native <methods>;
#    <fields>;
#}

# 3) Manifest 自动初始化：没有在 Manifest 里声明的 ContentProvider / androidx.startup Initializer
#    需要保留类名与无参构造。
#-keep class com.example.app.MyInitializer { <init>(); }
