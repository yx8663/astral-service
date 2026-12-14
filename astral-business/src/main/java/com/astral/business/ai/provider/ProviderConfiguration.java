package com.astral.business.ai.provider;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ProviderConfiguration {

    @Bean
    public AiProvider aiProvider(@Value("${astral.ai.provider:openai}") String provider,
                                 @Value("${astral.ai.chat-mode:}") String chatMode,
                                 @Value("${astral.ai.base-url:}") String baseUrl,
                                 @Value("${astral.ai.model:}") String model,
                                 @Value("${astral.ai.api-key:}") String apiKey,
                                 @Value("${astral.ai.visual-mode:}") String visualMode,
                                 @Value("${astral.ai.file-mode:}") String fileMode,
                                 @Value("${astral.ai.visual-max-count:4}") int visualCount,
                                 @Value("${astral.ai.visual-max-bytes:5242880}") int visualBytes,
                                 @Value("${astral.ai.file-max-count:4}") int fileCount,
                                 @Value("${astral.ai.file-max-bytes:5242880}") int fileBytes) {
        // 保留已有配置的默认值，其他兼容服务只需指定基址和模型。
        if ("openai".equals(provider)) {
            if (baseUrl.isEmpty()) baseUrl = "https://api.openai.com/v1";
            if (model.isEmpty()) model = "gpt-4.1";
            if (chatMode.isEmpty()) chatMode = "responses";
        } else if ("deepseek".equals(provider)) {
            if (baseUrl.isEmpty()) baseUrl = "https://api.deepseek.com";
            if (model.isEmpty()) model = "deepseek-flash";
        }
        if (provider.trim().isEmpty() || baseUrl.trim().isEmpty() || model.trim().isEmpty()) {
            throw new IllegalArgumentException("请配置 astral.ai.provider、base-url 和 model");
        }
        if (chatMode.isEmpty()) chatMode = "chat_completions";
        boolean responses = "responses".equals(chatMode);
        AttachmentPolicy policy = new AttachmentPolicy(
                visualMode.isEmpty() ? (responses ? "input_image" : "disabled") : visualMode, visualCount, visualBytes,
                fileMode.isEmpty() ? (responses ? "input_file" : "disabled") : fileMode, fileCount, fileBytes);
        if (responses) {
            return new ResponsesProvider(provider, baseUrl, model, apiKey, policy);
        }
        if ("chat_completions".equals(chatMode)) {
            return new ChatCompletionsProvider(provider, baseUrl, model, apiKey, policy);
        }
        throw new IllegalArgumentException("astral.ai.chat-mode 仅支持 responses 或 chat_completions");
    }
}
