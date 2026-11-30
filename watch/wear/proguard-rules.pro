# Error text falls back to an exception's class name when it has no message
# (javaClass.simpleName), so exception classes keep their names.
-keepnames class * extends java.lang.Throwable
