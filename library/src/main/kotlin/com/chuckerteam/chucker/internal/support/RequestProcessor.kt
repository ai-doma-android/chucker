package com.chuckerteam.chucker.internal.support

import android.content.Context
import com.chuckerteam.chucker.R
import com.chuckerteam.chucker.api.BodyDecoder
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.internal.data.entity.HttpTransaction
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okio.Buffer
import okio.ByteString
import okio.ForwardingSink
import okio.IOException
import okio.buffer

internal class RequestProcessor(
    private val context: Context,
    private val collector: ChuckerCollector,
    private val maxContentLength: Long,
    private val headersToRedact: Set<String>,
    private val bodyDecoders: List<BodyDecoder>,
) {
    fun process(request: Request, transaction: HttpTransaction) {
        processMetadata(request, transaction)
        processPayload(request, transaction)
        collector.onRequestSent(transaction)
    }

    private fun processMetadata(request: Request, transaction: HttpTransaction) {
        transaction.apply {
            requestHeadersSize = request.headers.byteCount()
            request.headers.redact(headersToRedact).let {
                setRequestHeaders(it)
                setGraphQlOperationName(it)
            }
            populateUrl(request.url)
            graphQlDetected = isGraphQLRequest(this.graphQlOperationName, request)

            requestDate = System.currentTimeMillis()
            method = request.method
            requestContentType = request.body?.contentType()?.toString()
            requestPayloadSize = request.body?.contentLength()
        }
    }

    private fun processPayload(request: Request, transaction: HttpTransaction) {
        val body = request.body ?: return
        if (body is MultipartBody || body.contentType()?.type == "multipart" || maxContentLength <= 0) return
        if (body.isOneShot()) {
            Logger.info("Skipping one shot request body")
            return
        }
        if (body.isDuplex()) {
            Logger.info("Skipping duplex request body")
            return
        }

        val captured = Buffer()
        try {
            val truncated = captureBody(body, captured)
            if (truncated && request.headers.hasCompressedContentEncoding) return

            val limitingSource = LimitingSource(captured.uncompress(request.headers), maxContentLength)
            val payload = Buffer().apply { limitingSource.use { writeAll(it) } }
            val decoded = decodePayload(request, payload.readByteString())
            transaction.requestBody = decoded
            transaction.isRequestBodyEncoded = decoded == null
            if (decoded != null && (truncated || limitingSource.isThresholdReached)) {
                transaction.requestBody += context.getString(R.string.chucker_body_content_truncated)
            }
        } catch (e: IOException) {
            Logger.error("Failed to read request payload", e)
        }
    }

    private fun captureBody(body: RequestBody, captured: Buffer): Boolean {
        val sink = object : ForwardingSink(captured) {
            override fun write(source: Buffer, byteCount: Long) {
                val remaining = maxContentLength - captured.size
                super.write(source, minOf(byteCount, remaining))
                if (byteCount > remaining) throw CaptureLimitReached()
            }
        }.buffer()

        return try {
            body.writeTo(sink)
            sink.emit()
            false
        } catch (_: CaptureLimitReached) {
            true
        }
    }

    private class CaptureLimitReached : IOException()

    private fun decodePayload(request: Request, body: ByteString) = bodyDecoders.asSequence()
        .mapNotNull { decoder ->
            try {
                Logger.info("Decoding with: $decoder")
                decoder.decodeRequest(request, body)
            } catch (e: IOException) {
                Logger.warn("Decoder $decoder failed to process request payload", e)
                null
            }
        }.firstOrNull()

    private fun isGraphQLRequest(graphQLOperationName: String?, request: Request) =
        graphQLOperationName != null ||
        request.url.pathSegments.contains("graphql") ||
        request.url.host.contains("graphql")
}
