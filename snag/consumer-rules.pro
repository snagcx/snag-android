# Snag SDK: keep serializable models (kotlinx.serialization)
-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class cx.snag.**$$serializer { *; }
-keepclassmembers class cx.snag.** { *** Companion; }
-keepclasseswithmembers class cx.snag.** { kotlinx.serialization.KSerializer serializer(...); }
-dontwarn com.android.billingclient.**
-dontwarn com.android.installreferrer.**
# Offers read Play Billing 8's product details result by name (cx.snag.PlayBilling), so it must keep its name.
-keepclassmembers class com.android.billingclient.api.QueryProductDetailsResult { public java.util.List getProductDetailsList(); }
