package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyRequestFailureTest {
    private fun error(raw: String) = JSONObject(raw).getJSONObject("error")

    @Test fun `authentication and permission failures are typed as AUTH`() {
        assertEquals(ReplyFailureKind.AUTH, ReplyRequestFailure.service(401, null).kind)
        assertEquals(ReplyFailureKind.AUTH, ReplyRequestFailure.service(403, null).kind)
        assertEquals(ReplyFailureKind.AUTH,
            ReplyRequestFailure.service(400, error("""{"error":{"code":"invalid_api_key"}}""")).kind)
        assertEquals(ReplyFailureKind.AUTH,
            ReplyRequestFailure.service(400, error("""{"error":{"type":"permission_denied"}}""")).kind)
    }

    @Test fun `rate limit and quota are distinct so the UI can say the right thing`() {
        assertEquals(ReplyFailureKind.RATE_LIMIT, ReplyRequestFailure.service(429, null).kind)
        assertEquals(ReplyFailureKind.RATE_LIMIT,
            ReplyRequestFailure.service(400, error("""{"error":{"code":"rate_limit_exceeded"}}""")).kind)
        assertEquals(ReplyFailureKind.QUOTA, ReplyRequestFailure.service(402, null).kind)
        // Gateways can return 403 for quota: the explicit quota code must win over generic permission status.
        assertEquals(ReplyFailureKind.QUOTA,
            ReplyRequestFailure.service(400, error("""{"error":{"code":"insufficient_balance"}}""")).kind)
        assertEquals(ReplyFailureKind.QUOTA,
            ReplyRequestFailure.service(403, error("""{"error":{"code":"insufficient_quota"}}""")).kind)
        assertEquals("模型账户额度不足，请检查余额或配额（HTTP 402）", ReplyRequestFailure.service(402, null).message)
    }

    @Test fun `status families map to endpoint redirect and service`() {
        assertEquals(ReplyFailureKind.ENDPOINT, ReplyRequestFailure.service(404, null).kind)
        assertEquals(ReplyFailureKind.REDIRECT, ReplyRequestFailure.service(302, null).kind)
        assertEquals(ReplyFailureKind.SERVICE, ReplyRequestFailure.service(500, null).kind)
        assertEquals(ReplyFailureKind.SERVICE, ReplyRequestFailure.service(503, null).kind)
        assertEquals(ReplyFailureKind.SERVICE, ReplyRequestFailure.service(null, null).kind)
    }

    @Test fun `context limit keeps its own guidance instead of being folded into a generic rejection`() {
        assertEquals(ReplyFailureKind.CONTEXT_LIMIT, ReplyRequestFailure.service(413, null).kind)
        assertEquals(ReplyFailureKind.CONTEXT_LIMIT,
            ReplyRequestFailure.service(400, error("""{"error":{"message":"maximum context length is 65536"}}""")).kind)
        assertEquals(ReplyFailureKind.CONTEXT_LIMIT,
            ReplyRequestFailure.service(400, error("""{"error":{"code":"context_length_exceeded"}}""")).kind)
    }

    @Test fun `plain 400 and 422 keep the legacy message the panel already showed`() {
        val bad = ReplyRequestFailure.service(422, error("""{"error":{"message":"unknown field thinking"}}"""))
        assertEquals(ReplyFailureKind.BAD_REQUEST, bad.kind)
        assertTrue(bad.message!!.contains("接口地址、模型或上下文长度"))
        assertEquals(ReplyFailureKind.BAD_REQUEST, ReplyRequestFailure.ofBody(400, "not json at all").kind)
        assertEquals("reason=BAD_REQUEST http=422", bad.diagnostic)
    }

    @Test fun `image capability wording is detected only for rejection statuses`() {
        val message = JSONObject("""{"error":{"message":"This model does not support images"}}""").getJSONObject("error")
        assertEquals(ReplyFailureKind.IMAGE_UNSUPPORTED, ReplyRequestFailure.service(400, message).kind)
        // 5xx 仍然按服务端故障处理，不能误报成图片不支持。
        assertEquals(ReplyFailureKind.SERVICE, ReplyRequestFailure.service(500, message).kind)
        assertEquals(ReplyFailureKind.IMAGE_UNSUPPORTED,
            ReplyRequestFailure.service(400, error("""{"error":{"message":"不支持图片输入"}}""")).kind)
    }

    @Test fun `stream option rejection is only reported for 400 and 422`() {
        val rejects = ReplyRequestFailure.service(400,
            error("""{"error":{"message":"Unsupported parameter: stream_options"}}"""))
        assertTrue(rejects.rejectsStreamOptions)
        assertFalse(ReplyRequestFailure.service(429,
            error("""{"error":{"message":"Unsupported parameter: stream_options"}}""")).rejectsStreamOptions)
    }

    @Test fun `guidance never contains the server message`() {
        val failure = ReplyRequestFailure.service(401,
            error("""{"error":{"message":"Incorrect API key provided: sk-abc123"}}"""))
        assertFalse(failure.message!!.contains("sk-abc123"))
        assertEquals("API Key 无效或模型权限不可用，请检查模型配置（HTTP 401）", failure.message)
    }
}
