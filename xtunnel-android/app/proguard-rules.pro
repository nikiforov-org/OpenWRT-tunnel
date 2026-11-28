# org.nikiforov.xtunnel.Core: its native methods are found by their JNI names (the default rules keep native methods
# and the names of their classes)
-keepclasseswithmembernames class org.nikiforov.xtunnel.Core { native <methods>; }
