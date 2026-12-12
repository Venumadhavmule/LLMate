package com.llmate.openai;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.routing.RouterTestSupportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** LiteLLM {@code GET /v1/model/info}: deployments with catalogue data, no credentials. */
class OpenAiModelInfoControllerTest {

    @Test
    void listsDeploymentsWithPricesAndWithoutKeys() throws Exception {
        var f = RouterTestSupportAccess.scriptedGroup("g", "x", "grp", e -> {
            e.setId("dep-1");
            e.setRpm(60);
            e.setMaxInputTokens(8000);
            e.setInputCostPerMillion(2.5);
            e.setOutputCostPerMillion(10.0);
        });
        MockMvc m = MockMvcBuilders.standaloneSetup(new OpenAiModelInfoController(f.gateway()))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
        m.perform(get("/v1/model/info")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].model_name").value("grp"))
                .andExpect(jsonPath("$.data[0].litellm_params.model").value("openai-compatible/m"))
                .andExpect(jsonPath("$.data[0].litellm_params.api_base").value("http://x"))
                .andExpect(jsonPath("$.data[0].litellm_params.rpm").value(60))
                .andExpect(jsonPath("$.data[0].litellm_params.api_key").doesNotExist())
                .andExpect(jsonPath("$.data[0].model_info.id").value("dep-1"))
                .andExpect(jsonPath("$.data[0].model_info.db_model").value(false))
                .andExpect(jsonPath("$.data[0].model_info.max_input_tokens").value(8000))
                .andExpect(jsonPath("$.data[0].model_info.input_cost_per_token").value(2.5e-6))
                .andExpect(jsonPath("$.data[0].model_info.output_cost_per_token").value(1.0e-5));
        m.perform(get("/v1/model/info").param("litellm_model_id", "dep-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
        m.perform(get("/v1/model/info").param("litellm_model_id", "nope")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("litellm_model_id"));
    }
}
