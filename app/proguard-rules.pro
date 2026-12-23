# SSH providers register algorithm implementations by class name. Preserve that contract.
-keep class org.bouncycastle.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-keep class net.schmizz.sshj.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.kerberos.**
-dontwarn javax.security.auth.login.**
-dontwarn sun.security.x509.X509Key
-dontwarn javax.naming.**
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
