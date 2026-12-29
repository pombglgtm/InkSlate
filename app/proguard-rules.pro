# Persistent CBOR discriminators and generated serializers are wire format.
-keep class com.inkslate.canvas.** { *; }
-keep interface com.inkslate.canvas.** { *; }
-keep class com.inkslate.storage.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
# PDFBox resolves fonts and glyph dictionaries relative to its package.
-keep class com.tom_roush.** { *; }
-keepdirectories com/tom_roush/pdfbox/**
# Optional JPEG2000 codec absent in pdfbox-android. No JPX transcoding in InkSlate.
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder
