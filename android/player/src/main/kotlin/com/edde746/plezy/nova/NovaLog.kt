package com.edde746.plezy.nova

import com.edde746.plezy.log.Log as AppLog

/** The Nova engine's log calls, on Plezy's log so they reach the web remote's Logs tab and recordings. */
internal object Log {
    fun d(tag: String, message: String) = AppLog.d(tag) { message }
    fun i(tag: String, message: String) = AppLog.i(tag) { message }
    fun w(tag: String, message: String, error: Throwable? = null) = AppLog.w(tag, error) { message }
    fun e(tag: String, message: String, error: Throwable? = null) = AppLog.e(tag, error) { message }
}
