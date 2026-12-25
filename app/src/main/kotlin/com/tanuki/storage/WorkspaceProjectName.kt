package com.tanuki.storage

import java.text.Normalizer
import java.util.Locale

/** 在工作区创建项目与按项目授权工具共用同一名称规则。普通文件夹仍遵循文件管理器原有规则。 */
internal object WorkspaceProjectName {
    private val restricted = Regex(
        """(?:^|[ ._@+-])(?:accounts?|creds?|credentials?|cookies?|id_(?:rsa|dsa|ed\d+|ecdsa)|private|""" +
            """(?:api|access|secret|signing)[ ._-]?keys?|secrets?|tokens?|passwords?|passwds?|keystores?|""" +
            """(?:access|refresh|id)tokens?|vaults?|oauth\w*|auth|ssh|gpg|gnupg|aws|gcloud|""" +
            """service[ ._-]?accounts?|google-services|googleservice-info|adminsdk\w*)(?:$|[ ._@+-])"""
    )
    private val privateSuffix = Regex(
        """\.(?:pem|pfx|p12|key|keystore|jks|asc|kdbx?|gpg|db|db3|sqlite\d?|env|p8|der|ovpn|ppk|p7b|cer)$"""
    )

    /** 目录、文件和项目统一过滤。已知凭据文件只做额外拦截，不能识别任意普通源码内的秘密。 */
    fun visible(name: String): Boolean {
        if (name.isEmpty() || name.length > 150 || name.toByteArray().size > 150 ||
            name.startsWith('.') || name.endsWith('.') || name.trim() != name ||
            !Normalizer.isNormalized(name, Normalizer.Form.NFKC) ||
            name.any { !it.isLetterOrDigit() && it !in " ._+-@,()[]" }) return false
        val lower = name.lowercase(Locale.ROOT)
        return lower !in setOf("gradle.properties", "local.properties", "netrc", "npmrc", "gitconfig") &&
            !restricted.containsMatchIn(lower) && !privateSuffix.containsMatchIn(lower)
    }
}
