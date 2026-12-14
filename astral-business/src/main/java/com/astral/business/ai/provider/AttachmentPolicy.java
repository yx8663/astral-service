package com.astral.business.ai.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;

import static com.astral.business.ai.provider.StreamingProvider.JSON;

final class AttachmentPolicy {
    private static final int MAX_EDGE = 4096;
    private final Input images;
    private final Input files;

    AttachmentPolicy(String visualMode, int visualCount, int visualBytes, String fileMode, int fileCount, int fileBytes) {
        switch (visualMode) {
            case "disabled": images = new Input(visualMode, 0, 0); break;
            case "input_image": images = new Input(visualMode, visualCount, visualBytes, "image/png", "image/jpeg"); break;
            default: throw new IllegalArgumentException("不支持的图片输入模式");
        }
        switch (fileMode) {
            case "disabled": files = new Input(fileMode, 0, 0); break;
            case "text_inline":
                files = new Input(fileMode, fileCount, fileBytes, "text/plain", "text/markdown", "application/json");
                break;
            case "input_file":
                files = new Input(fileMode, fileCount, fileBytes, "text/plain", "text/markdown", "application/json", "application/pdf");
                break;
            default: throw new IllegalArgumentException("不支持的文件输入模式");
        }
    }

    ObjectNode capabilities(String provider, String mode) {
        ObjectNode result = JSON.createObjectNode().put("provider", provider).put("chatMode", mode)
                .put("visualInputSupported", images.maxCount > 0).put("fileInputSupported", files.maxCount > 0);
        images.describe(result.putObject("visualInput"));
        files.describe(result.putObject("fileInput"));
        return result;
    }

    long maxEncodedBytes() {
        return images.maxCount * images.encodedSize + files.maxCount * files.encodedSize;
    }

    private static final class Input {
        final String mode;
        final int maxCount;
        final int maxBytes;
        final long encodedSize;
        final List<String> types;

        Input(String mode, int maxCount, int maxBytes, String... types) {
            if (types.length > 0 && (maxCount < 1 || maxBytes < 1)) {
                throw new IllegalArgumentException("启用附件时数量和大小上限必须为正数");
            }
            this.mode = mode;
            this.maxCount = maxCount;
            this.maxBytes = maxBytes;
            this.encodedSize = 4 * ((maxBytes + 2L) / 3);
            this.types = Arrays.asList(types);
        }

        void describe(ObjectNode target) {
            target.put("mode", mode).put("maxCount", maxCount).put("maxBytes", maxBytes);
            types.forEach(target.putArray("mimeTypes")::add);
        }
    }

    /** 只为当前请求生成模型输入。文本内联也不回写到用户消息。 */
    ArrayNode parts(ObjectNode request) {
        ArrayNode parts = JSON.createArrayNode();
        append(parts, request.path("visualAttachments"), images);
        append(parts, request.path("fileAttachments"), files);
        return parts;
    }

    private void append(ArrayNode parts, JsonNode items, Input allowed) {
        if (items.isMissingNode()) {
            return;
        }
        if (!items.isArray() || items.size() > allowed.maxCount) {
            throw new IllegalArgumentException("当前模型不支持该类附件或附件数量超限");
        }
        for (JsonNode item : items) {
            String mime = item.path("mimeType").asText("");
            String name = item.path("name").asText("");
            String url = item.path("dataUrl").asText("");
            String prefix = "data:" + mime + ";base64,";
            JsonNode size = item.path("size");
            if (!allowed.types.contains(mime) || !item.path("name").isTextual() || name.trim().isEmpty()
                    || name.length() > 255 || name.matches("(?s).*[\\p{Cntrl}/\\\\].*")
                    || !url.startsWith(prefix) || url.length() - prefix.length() > allowed.encodedSize
                    || !size.isIntegralNumber() || !size.canConvertToInt() || size.intValue() <= 0
                    || size.intValue() > allowed.maxBytes) {
                throw new IllegalArgumentException("附件类型、名称或大小无效");
            }
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(url.substring(prefix.length()));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("附件编码无效");
            }
            if (bytes.length != size.intValue()) {
                throw new IllegalArgumentException("附件实际大小与声明不符");
            }
            if (mime.startsWith("image/")) {
                validateImage(mime, bytes);
                parts.addObject().put("type", "input_image").put("image_url", url);
            } else {
                String text = validateFile(mime, bytes);
                if ("text_inline".equals(allowed.mode)) {
                    parts.addObject().put("type", "input_text").put("text", "\n附件 " + name + "\n" + text);
                } else {
                    parts.addObject().put("type", "input_file").put("filename", name).put("file_data", url);
                }
            }
        }
    }

    private void validateImage(String mime, byte[] bytes) {
        try (MemoryCacheImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IOException();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input);
                if (!mime.equalsIgnoreCase("image/" + reader.getFormatName())
                        || reader.getWidth(0) > MAX_EDGE || reader.getHeight(0) > MAX_EDGE) {
                    throw new IOException();
                }
                reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException ex) {
            throw new IllegalArgumentException("图片格式无效或宽高超过 " + MAX_EDGE + " 像素");
        }
    }

    private String validateFile(String mime, byte[] bytes) {
        if ("application/pdf".equals(mime)) {
            if (bytes.length < 10 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")
                    || !new String(bytes, bytes.length - 10, 10, StandardCharsets.US_ASCII).trim().endsWith("%%EOF")) {
                throw new IllegalArgumentException("PDF 文件格式无效");
            }
            return "";
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (text.indexOf('\0') >= 0 || text.startsWith("%PDF-")
                    || ("application/json".equals(mime) && JSON.readTree(text).isMissingNode())) {
                throw new IOException();
            }
            return text;
        } catch (IOException ex) {
            throw new IllegalArgumentException("文本附件必须为有效 UTF-8，且内容符合声明格式");
        }
    }
}
