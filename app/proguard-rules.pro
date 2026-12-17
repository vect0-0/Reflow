# PDFBox maps filter names, font tables, codecs and security handlers at runtime.
-keepnames class com.tom_roush.**
# Optional JPX plugin not present in either variant of pdfbox-android.
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder
-keep class com.tom_roush.pdfbox.pdmodel.encryption.** extends com.tom_roush.pdfbox.pdmodel.encryption.SecurityHandler { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class ** extends java.security.Provider { *; }
# Formula commands are bound by name from bundled XML.
-keep class ru.noties.jlatexmath.** { *; }
-keep class org.scilab.forge.jlatexmath.** { *; }
