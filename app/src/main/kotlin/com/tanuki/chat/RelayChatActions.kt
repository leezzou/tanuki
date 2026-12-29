package com.tanuki.chat

/** 远程聊天的所有可调用能力。即使页面误发了其它宿主指令，也不能落到本机。 */
internal fun relayChatAction(method: String): Boolean = when (method) {
    "tasks", "hosts", "link", "select", "create", "rename", "edit", "send", "stop", "refresh", "viewport", "older",
    "approval", "questionReply", "dismiss", "image", "clipboard", "file", "retryFile", "remove", "readAloud", "stopReading",
    "call", "hangup", "mute", "interrupt", "forkReply", "retryReply", "shareReply",
    "hubCatalog", "hubSelectModel" -> true
    else -> false
}
