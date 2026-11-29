# kotlinx.serialization keeps generated serializers through its own bundled rules.
-keep,includedescriptorclasses class dev.rmng.watch.shared.**$$serializer { *; }
-keepclassmembers class dev.rmng.watch.shared.** {
    *** Companion;
}
