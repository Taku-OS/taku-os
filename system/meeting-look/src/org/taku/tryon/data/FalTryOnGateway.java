// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.data;

import android.util.Base64;
import java.io.*;
import org.json.*;
import org.taku.tryon.domain.*;

/** FASHN's asynchronous contract stays entirely outside UI and use cases. */
public final class FalTryOnGateway implements TryOnGateway {
    private static final String SUBMIT = "https://queue.fal.run/fal-ai/fashn/tryon/v1.6";
    private static final String REQUESTS = "https://queue.fal.run/fal-ai/fashn/requests/";
    private final FalKeyStore credentials;
    private final HttpTransport http;
    public FalTryOnGateway(FalKeyStore credentials, HttpTransport http) { this.credentials = credentials; this.http = http; }
    public String id() { return "fal-fashn-v1.6"; }
    public void validateConfiguration() throws GatewayException {
        try { credentials.get(); } catch (Exception e) { throw new GatewayException("KEY_REQUIRED", "请先配置有效的 fal Key", true); }
    }
    private String dataUri(Asset asset) throws IOException {
        byte[] bytes;
        try (InputStream in = new FileInputStream(asset.localPath)) { bytes = HttpTransport.readBounded(in, 3 * 1024 * 1024); }
        if (bytes.length != asset.byteCount) throw new IOException("素材已变化，请重新导入");
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes); StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b & 255));
            if (!hex.toString().equals(asset.sha256)) throw new IOException("素材已变化，请重新导入");
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException("无法校验素材"); }
        return "data:" + asset.mimeType + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
    }
    public Submission submit(Asset person, Asset garment) throws GatewayException {
        JSONObject body; String key;
        try {
            key = credentials.get();
            body = new JSONObject().put("model_image", dataUri(person)).put("garment_image", dataUri(garment))
                .put("mode", "balanced").put("category", "auto").put("garment_photo_type", "auto")
                .put("num_samples", 1).put("segmentation_free", true).put("output_format", "png");
        } catch (Exception e) { throw new GatewayException("INPUT_UNAVAILABLE", "凭据或照片不可用，请检查后重新确认", true); }
        try {
            JSONObject answer = http.json("POST", SUBMIT, body, key);
            String requestId = answer.optString("request_id", ""); checkId(requestId);
            return new Submission(requestId);
        } catch (HttpTransport.HttpFailure e) {
            boolean rejected = e.status >= 400 && e.status < 500 && e.status != 408;
            throw new GatewayException("HTTP_" + e.status, e.getMessage(), rejected);
        } catch (Exception e) { throw new GatewayException("SUBMISSION_UNKNOWN", "提交结果未知，请核对 fal 记录；不会自动重新生成", false); }
    }
    private void checkId(String id) throws IOException { if (id == null || !id.matches("[A-Za-z0-9-]{1,128}")) throw new IOException("任务标识无效"); }
    public Progress getStatus(String requestId) throws GatewayException {
        try {
            checkId(requestId); String key = credentials.get();
            JSONObject status = http.json("GET", REQUESTS + requestId + "/status", null, key);
            switch (status.optString("status")) {
                case "IN_QUEUE": return new Progress(JobState.QUEUED, null, null, null);
                case "IN_PROGRESS": return new Progress(JobState.RUNNING, null, null, null);
                case "COMPLETED":
                    if (status.has("error") && !status.isNull("error")) return new Progress(JobState.FAILED, null, "GENERATION_FAILED", "生成失败，请查看 fal 任务记录");
                    JSONObject result = http.json("GET", REQUESTS + requestId, null, key);
                    JSONArray images = result.optJSONArray("images");
                    if (images == null || images.length() != 1) return new Progress(JobState.FAILED, null, "INVALID_RESULT", "结果格式不符合单张试穿要求");
                    String url = images.getJSONObject(0).getString("url"); HttpTransport.checkMediaUrl(url);
                    return new Progress(JobState.SUCCEEDED, url, null, null);
                default: throw new IOException("任务状态暂不可识别");
            }
        } catch (HttpTransport.HttpFailure e) { throw new GatewayException("HTTP_" + e.status, e.getMessage(), false); }
        catch (Exception e) { throw new GatewayException("STATUS_UNAVAILABLE", "暂时无法查询，请稍后继续查询原任务", false); }
    }
}
