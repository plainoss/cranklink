# The Rust core (native/src/java_gatt.rs, native/src/java_usb.rs) calls AndroidGatt
# and AndroidUsb methods by name over JNI, and lib.rs exports
# Java_app_plainoss_cranklink_NativeCore_invoke. R8 cannot see these uses, so keep
# those names unchanged.
-keep class app.plainoss.cranklink.AndroidGatt {
    public <methods>;
}
-keep class app.plainoss.cranklink.AndroidUsb {
    public <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class app.plainoss.cranklink.NativeCore {
    native <methods>;
}
-keep class app.plainoss.cranklink.NativeCore { *; }
