package ru.zgys.personalassistant.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.env.StandardEnvironment;

@EnabledIfSystemProperty(named = "model.live", matches = "true")
class LanguageModelLiveTest {
    @Test
    void obtainsTextAndStructuredDataOverHttps() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        LanguageModel model = new ModelConfiguration().languageModel(new StandardEnvironment(), mapper);
        ObjectNode schema = mapper.readValue("""
                {"type":"object","required":["answer"],"additionalProperties":false,
                 "properties":{"answer":{"enum":["готово"]}}}
                """, ObjectNode.class);

        assertThat(model.text("Ответь одним словом по-русски.", "Напиши слово готово."))
                .containsIgnoringCase("готово");
        assertThat(model.structured("Верни JSON с ключом answer.", "Значение answer — готово.", schema))
                .isEqualTo(mapper.readTree("{\"answer\":\"готово\"}"));
    }
}
