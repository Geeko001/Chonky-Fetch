package com.dm.app

/** Kotlin-callable JNI boundary; state and chunk transfers are implemented in rust/src/lib.rs. */
object NativeEngine {
    init { System.loadLibrary("dm_engine") }
    external fun init(privateDirectory: String): String
    external fun probe(url: String): String
    external fun create(url: String, name: String, workers: Int, resumable: Boolean): String
    external fun start(id: String): String
    external fun pause(id: String): String
    external fun resume(id: String): String
    external fun cancel(id: String): String
    external fun list(): String
    external fun shutdown(): String
    external fun clearFinished(): String
}
