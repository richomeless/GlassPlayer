# قواعد R8: مكتبات ميديا وكومبوز تجيب قواعدها معها، هنا بس نسكّت تحذيرات المكتبات الاختيارية
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.j2objc.annotations.**
-dontwarn org.codehaus.mojo.animal_sniffer.**

# جسر الجافاسكربت للمتصفح الداخلي (لقط الفيديوهات): لازم تبقى الدوال بأسمائها
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
