# The JNI shim calls these by name.
-keep class io.hermesh.android.CoreJNI { native <methods>; }
-keep class io.hermesh.android.CoreError { <init>(byte[], byte[]); }
# protobuf-javalite reads the generated messages' fields by reflection.
-keep class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
