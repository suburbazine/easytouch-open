# Keep serialization models and Paho MQTT classes
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class dev.easytouch.rv.protocol.** { *; }
-keep class org.eclipse.paho.client.mqttv3.** { *; }
