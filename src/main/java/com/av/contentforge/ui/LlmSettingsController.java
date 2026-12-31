package com.av.contentforge.ui;

import com.av.contentforge.ai.LlmRuntimeClientRegistry;
import com.av.contentforge.ai.LlmRuntimeClientRegistry.LlmConnectionTestException;
import com.av.contentforge.config.LlmConfiguration;
import com.av.contentforge.config.LlmSettingsService;
import com.av.contentforge.config.LlmSettingsUpdate;
import java.math.BigDecimal;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/ui/llm")
public class LlmSettingsController {
    private static final Logger log = LoggerFactory.getLogger(LlmSettingsController.class);

    private final LlmSettingsService settingsService;
    private final LlmRuntimeClientRegistry runtimeClientRegistry;

    public LlmSettingsController(
            LlmSettingsService settingsService,
            LlmRuntimeClientRegistry runtimeClientRegistry
    ) {
        this.settingsService = settingsService;
        this.runtimeClientRegistry = runtimeClientRegistry;
    }

    @GetMapping
    public String settings(
            Model model,
            @RequestParam(required = false) String provider
    ) {
        Optional<LlmConfiguration> activeConfiguration = settingsService.activeConfiguration();
        String selectedProvider = provider != null
                ? provider
                : activeConfiguration.map(LlmConfiguration::provider)
                        .orElseGet(() -> settingsService.currentForDisplay().provider());
        LlmConfiguration configuration = settingsService.configurationForProvider(selectedProvider);
        model.addAttribute("settings", configuration);
        model.addAttribute("credentialConfigured", configuration.credentialConfigured());
        model.addAttribute("activeProvider", activeConfiguration.map(LlmConfiguration::provider).orElse(null));
        model.addAttribute("activeVersion", activeConfiguration.map(LlmConfiguration::version).orElse(0L));
        return "ui/llm-settings";
    }

    @PostMapping
    public String save(
            @RequestParam String provider,
            @RequestParam String endpointUrl,
            @RequestParam String researchModel,
            @RequestParam String writerModel,
            @RequestParam String criticModel,
            @RequestParam double temperature,
            @RequestParam double topP,
            @RequestParam int maxTokens,
            @RequestParam int maxInputTokens,
            @RequestParam int requestTimeoutSeconds,
            @RequestParam int maxRetries,
            @RequestParam int maxRevisions,
            @RequestParam(required = false) BigDecimal maxRunCostUsd,
            @RequestParam(required = false) String apiKey,
            @RequestParam(defaultValue = "false") boolean clearApiKey,
            RedirectAttributes redirectAttributes
    ) {
        try {
            LlmConfiguration saved = settingsService.save(new LlmSettingsUpdate(
                    provider,
                    endpointUrl,
                    researchModel,
                    writerModel,
                    criticModel,
                    temperature,
                    topP,
                    maxTokens,
                    maxInputTokens,
                    requestTimeoutSeconds,
                    maxRetries,
                    maxRevisions,
                    maxRunCostUsd,
                    apiKey,
                    clearApiKey
            ));
            redirectAttributes.addFlashAttribute(
                    "llmSuccess",
                    "LLM settings saved as version " + saved.version() + ". New runs will use it; existing runs and revisions keep their saved version."
            );
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirectAttributes.addFlashAttribute(
                    "llmError",
                    ex.getMessage() == null ? "LLM settings could not be saved." : ex.getMessage()
            );
        }
        return "redirect:/ui/llm";
    }

    @PostMapping("/test")
    public String testConnection(RedirectAttributes redirectAttributes) {
        Optional<LlmConfiguration> activeConfiguration = settingsService.activeConfiguration();
        if (activeConfiguration.isEmpty()) {
            redirectAttributes.addFlashAttribute(
                    "llmError",
                    "Save settings before testing the connection."
            );
            return "redirect:/ui/llm";
        }
        try {
            runtimeClientRegistry.testConnection(
                    settingsService.runtimeConfiguration(activeConfiguration.get().version())
            );
            redirectAttributes.addFlashAttribute(
                    "llmSuccess",
                    "Connection test succeeded. The provider may charge for this request."
            );
        } catch (LlmConnectionTestException ex) {
            redirectAttributes.addFlashAttribute("llmError", ex.getMessage());
        } catch (IllegalStateException ex) {
            log.warn("llm.settings.connection_test_configuration_error version={} errorType={}",
                    activeConfiguration.get().version(), ex.getClass().getSimpleName());
            redirectAttributes.addFlashAttribute(
                    "llmError",
                    "The saved credential could not be loaded. Verify the encryption key and review server logs."
            );
        }
        return "redirect:/ui/llm";
    }
}
