package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackErrorClassifierTest {

    @Test
    fun `classifies HTTP codes and error messages accurately`() {
        assertEquals(PlaybackErrorClass.CONNECTION_LIMIT, PlaybackErrorClassifier.classify(httpCode = 429))
        assertEquals(PlaybackErrorClass.CONNECTION_LIMIT, PlaybackErrorClassifier.classify(message = "Account busy: max_connections reached"))
        assertEquals(PlaybackErrorClass.ACCESS_DENIED, PlaybackErrorClassifier.classify(httpCode = 403))
        assertEquals(PlaybackErrorClass.DEAD_CHANNEL, PlaybackErrorClassifier.classify(httpCode = 404))
        assertEquals(PlaybackErrorClass.DECODER, PlaybackErrorClassifier.classify(message = "MediaCodec init failed: unsupported codec"))
        assertEquals(PlaybackErrorClass.NETWORK, PlaybackErrorClassifier.classify(message = "SocketTimeoutException: timed out"))
    }

    @Test
    fun `applies bounded backoff policies without hammering access-denied or connection-limited portals`() {
        assertEquals(0, PlaybackErrorClassifier.policyFor(PlaybackErrorClass.ACCESS_DENIED).maxAttempts)
        assertEquals(1, PlaybackErrorClassifier.policyFor(PlaybackErrorClass.CONNECTION_LIMIT).maxAttempts)
        assertTrue(PlaybackErrorClassifier.policyFor(PlaybackErrorClass.DECODER).switchEngine)
        val net = PlaybackErrorClassifier.policyFor(PlaybackErrorClass.NETWORK)
        assertEquals(3, net.maxAttempts)
        assertTrue(net.delayForAttempt(5) <= net.maxBackoffMs)
    }
}
