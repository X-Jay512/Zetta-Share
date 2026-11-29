package dev.offlineshare.protocol

import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

data class PeerIdentity(
    val deviceName: String,
    val majorVersion: Int,
    val minorVersion: Int,
    val capabilities: Int,
)

object ProtocolHandshake {
    fun hostWithToken(
        input: InputStream,
        output: OutputStream,
        localDeviceName: String,
        tokenStore: OneTimeTokenStore,
        capabilities: Int = ProtocolConstants.DEFAULT_CAPABILITIES,
    ): PeerIdentity {
        val frame = FrameCodec.readRawFrame(input)
        val hello = FrameCodec.decodeMessage(frame) as? ProtocolMessage.Hello
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected HELLO frame")

        if (hello.major != ProtocolConstants.MAJOR_VERSION) {
            sendFatalError(output, ProtocolErrorCode.PROTOCOL_VIOLATION, "Unsupported protocol major ${hello.major}")
        }
        if (hello.authMode != AuthMode.TOKEN || !tokenStore.verifyAndConsume(hello.authMaterial)) {
            sendFatalError(output, ProtocolErrorCode.TOKEN_INVALID_OR_EXPIRED, "Invalid or expired token")
        }

        FrameCodec.writeMessage(
            output,
            ProtocolMessage.Hello(
                capabilities = capabilities,
                deviceName = localDeviceName,
                authMode = AuthMode.TOKEN,
                authMaterial = ByteArray(0),
            ),
        )
        FrameCodec.writeMessage(output, ProtocolMessage.AuthConfirm(accepted = true))

        return PeerIdentity(
            deviceName = hello.deviceName,
            majorVersion = hello.major,
            minorVersion = hello.minor,
            capabilities = hello.capabilities,
        )
    }

    fun clientWithToken(
        input: InputStream,
        output: OutputStream,
        localDeviceName: String,
        token: ByteArray,
        capabilities: Int = ProtocolConstants.DEFAULT_CAPABILITIES,
    ): PeerIdentity {
        require(token.size == 16) { "Token must be 16 bytes" }
        FrameCodec.writeMessage(
            output,
            ProtocolMessage.Hello(
                capabilities = capabilities,
                deviceName = localDeviceName,
                authMode = AuthMode.TOKEN,
                authMaterial = token,
            ),
        )

        val peerHello = readExpectedHello(input)
        val confirm = readExpectedConfirm(input)
        if (!confirm.accepted) {
            throw ProtocolException(ProtocolErrorCode.TOKEN_INVALID_OR_EXPIRED, "Peer rejected authentication")
        }
        return PeerIdentity(
            deviceName = peerHello.deviceName,
            majorVersion = peerHello.major,
            minorVersion = peerHello.minor,
            capabilities = peerHello.capabilities,
        )
    }

    suspend fun sasInitiator(
        input: InputStream,
        output: OutputStream,
        localDeviceName: String,
        localCertFpSha256: ByteArray,
        peerCertFpSha256: ByteArray,
        confirmSasCode: suspend (peerName: String, sixDigitCode: String) -> Boolean,
        capabilities: Int = ProtocolConstants.DEFAULT_CAPABILITIES,
        random: SecureRandom = SecureRandom(),
    ): PeerIdentity {
        val nonceA = ByteArray(32).also(random::nextBytes)
        val commitA = SecurityPrimitives.computeCommit(nonceA)

        FrameCodec.writeMessage(
            output,
            ProtocolMessage.Hello(
                capabilities = capabilities,
                deviceName = localDeviceName,
                authMode = AuthMode.SAS_COMMIT,
                authMaterial = commitA,
            ),
        )

        val peerHello = readExpectedHello(input)
        if (peerHello.authMode != AuthMode.SAS_COMMIT || peerHello.authMaterial.size != 32) {
            sendFatalError(output, ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected 32-byte responder nonce")
        }
        val nonceB = peerHello.authMaterial

        FrameCodec.writeMessage(output, ProtocolMessage.AuthReveal(nonceA))

        val sasCode = SecurityPrimitives.deriveSixDigitSas(
            initiatorNonce = nonceA,
            responderNonce = nonceB,
            initiatorCertFpSha256 = localCertFpSha256,
            responderCertFpSha256 = peerCertFpSha256,
        )
        val localOk = confirmSasCode(peerHello.deviceName, sasCode)
        FrameCodec.writeMessage(output, ProtocolMessage.AuthConfirm(localOk))
        val peerConfirm = readExpectedConfirm(input)

        if (!localOk || !peerConfirm.accepted) {
            throw ProtocolException(ProtocolErrorCode.UNAUTHENTICATED, "SAS verification rejected")
        }
        return PeerIdentity(
            deviceName = peerHello.deviceName,
            majorVersion = peerHello.major,
            minorVersion = peerHello.minor,
            capabilities = peerHello.capabilities,
        )
    }

    suspend fun sasResponder(
        input: InputStream,
        output: OutputStream,
        localDeviceName: String,
        localCertFpSha256: ByteArray,
        peerCertFpSha256: ByteArray,
        confirmSasCode: suspend (peerName: String, sixDigitCode: String) -> Boolean,
        capabilities: Int = ProtocolConstants.DEFAULT_CAPABILITIES,
        random: SecureRandom = SecureRandom(),
    ): PeerIdentity {
        val peerHello = readExpectedHello(input)
        if (peerHello.authMode != AuthMode.SAS_COMMIT || peerHello.authMaterial.size != 32) {
            sendFatalError(output, ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected 32-byte SAS commitment")
        }
        val commitA = peerHello.authMaterial
        val nonceB = ByteArray(32).also(random::nextBytes)

        FrameCodec.writeMessage(
            output,
            ProtocolMessage.Hello(
                capabilities = capabilities,
                deviceName = localDeviceName,
                authMode = AuthMode.SAS_COMMIT,
                authMaterial = nonceB,
            ),
        )

        val revealFrame = FrameCodec.readRawFrame(input)
        if (revealFrame.type == FrameType.ERROR) {
            val err = FrameCodec.decodeMessage(revealFrame) as ProtocolMessage.Error
            throw ProtocolException(ProtocolErrorCode.UNAUTHENTICATED, err.message)
        }
        val reveal = FrameCodec.decodeMessage(revealFrame) as? ProtocolMessage.AuthReveal
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected AUTH_REVEAL")

        val expectedCommit = SecurityPrimitives.computeCommit(reveal.nonceA)
        if (!SecurityPrimitives.constantTimeEquals(expectedCommit, commitA)) {
            sendFatalError(output, ProtocolErrorCode.UNAUTHENTICATED, "SAS commitment mismatch")
        }

        val sasCode = SecurityPrimitives.deriveSixDigitSas(
            initiatorNonce = reveal.nonceA,
            responderNonce = nonceB,
            initiatorCertFpSha256 = peerCertFpSha256,
            responderCertFpSha256 = localCertFpSha256,
        )
        val localOk = confirmSasCode(peerHello.deviceName, sasCode)
        val peerConfirm = readExpectedConfirm(input)
        FrameCodec.writeMessage(output, ProtocolMessage.AuthConfirm(localOk))

        if (!localOk || !peerConfirm.accepted) {
            throw ProtocolException(ProtocolErrorCode.UNAUTHENTICATED, "SAS verification rejected")
        }
        return PeerIdentity(
            deviceName = peerHello.deviceName,
            majorVersion = peerHello.major,
            minorVersion = peerHello.minor,
            capabilities = peerHello.capabilities,
        )
    }

    private fun readExpectedHello(input: InputStream): ProtocolMessage.Hello {
        val frame = FrameCodec.readRawFrame(input)
        if (frame.type == FrameType.ERROR) {
            val err = FrameCodec.decodeMessage(frame) as ProtocolMessage.Error
            throw ProtocolException(ProtocolErrorCode.TOKEN_INVALID_OR_EXPIRED, err.message)
        }
        return FrameCodec.decodeMessage(frame) as? ProtocolMessage.Hello
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected HELLO frame")
    }

    private fun readExpectedConfirm(input: InputStream): ProtocolMessage.AuthConfirm {
        val frame = FrameCodec.readRawFrame(input)
        if (frame.type == FrameType.ERROR) {
            val err = FrameCodec.decodeMessage(frame) as ProtocolMessage.Error
            throw ProtocolException(ProtocolErrorCode.TOKEN_INVALID_OR_EXPIRED, err.message)
        }
        return FrameCodec.decodeMessage(frame) as? ProtocolMessage.AuthConfirm
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected AUTH_CONFIRM frame")
    }

    private fun sendFatalError(output: OutputStream, code: ProtocolErrorCode, message: String): Nothing {
        runCatching {
            FrameCodec.writeMessage(output, ProtocolMessage.Error(code.code, fatal = true, message = message))
        }
        throw ProtocolException(code, message)
    }
}
