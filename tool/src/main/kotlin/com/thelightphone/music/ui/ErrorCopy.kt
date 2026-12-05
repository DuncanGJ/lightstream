package com.thelightphone.music.ui

/**
 * The line shown when a request got no answer. It tells a phone with no data connection from a
 * server that did not answer, so the user knows which side to fix. [retry] is the action the
 * screen offers, in lower case and without a full stop: "try again", "press play to retry".
 */
fun unreachableMessage(hasData: Boolean, retry: String): String =
    if (hasData) {
        "Error: server unreachable. ${retry.replaceFirstChar(Char::uppercase)}."
    } else {
        "No data connection. Turn on Wi-Fi or cellular, then $retry."
    }
