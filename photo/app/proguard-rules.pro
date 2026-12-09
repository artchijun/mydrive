# MediaPipe(새 사진 자동 정리의 그림 비교)는 protobuf 의 필드를 이름으로 찾음 → 줄이기(R8)가 이름을 바꾸거나 지우면
# "Field platform_ … not found" 로 죽음. 그 필드와 MediaPipe 가 JNI 로 부르는 것들을 그대로 둠
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**
-keep class com.google.protobuf.** { *; }
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.common.flogger.**
