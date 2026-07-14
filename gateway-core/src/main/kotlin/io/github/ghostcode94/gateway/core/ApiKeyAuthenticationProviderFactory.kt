package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.GatewayManagedHeaders
import io.github.ghostcode94.gateway.spi.AuthenticationProviderBinding
import io.github.ghostcode94.gateway.spi.AuthenticationProviderContext
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.CredentialDisposition
import io.github.ghostcode94.gateway.spi.SecretReference

class ApiKeyAuthenticationProviderFactory : AuthenticationProviderFactory {
    override val type: String = "api-key"

    override fun validate(options: Map<String, String>): List<String> = buildList {
        val supportedOptions = setOf("header", "secretRef", "subject", "scopes")
        (options.keys - supportedOptions).forEach { option ->
            add("unsupported option '$option'")
        }
        val header = options["header"]
        if (header.isNullOrBlank()) {
            add("requires options.header")
        } else if (!HTTP_FIELD_NAME.matches(header)) {
            add("options.header is not a valid HTTP header name")
        } else if (GatewayManagedHeaders.isForbiddenCredentialHeader(header)) {
            add("cannot use runtime-managed header '$header'")
        }
        if (options["secretRef"].isNullOrBlank()) {
            add("requires options.secretRef")
        }
        if ("subject" in options && options["subject"].isNullOrBlank()) {
            add("options.subject must not be blank when present")
        }
    }

    override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding {
        val header = context.options.getValue("header")
        val secret = context.secretResolver.resolve(SecretReference(context.options.getValue("secretRef")))
        if (secret == null || secret.all(Char::isWhitespace)) {
            secret?.fill('\u0000')
            throw ProviderStartupException("configured secret could not be resolved")
        }
        return AuthenticationProviderBinding(
            authenticator = ApiKeyAuthenticator(
                headerName = header,
                secret = secret,
                subject = context.options["subject"]?.takeIf { it.isNotBlank() } ?: context.providerId,
                scopes = context.options["scopes"]
                    ?.split(',')
                    ?.map(String::trim)
                    ?.filter(String::isNotEmpty)
                    ?.toSet()
                    .orEmpty(),
            ),
            challenge = "ApiKey",
            credentialDisposition = CredentialDisposition(stripHeaders = setOf(header)),
        )
    }

    private companion object {
        val HTTP_FIELD_NAME = Regex("^[!#\\x24%&'*+.^_`|~0-9A-Za-z-]+$")
    }
}

internal class ProviderStartupException(message: String) : IllegalStateException(message)
