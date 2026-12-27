package dev.portfolio.expense;

import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class JsonConfig {
    @Bean
    Jackson2ObjectMapperBuilderCustomizer expenseInputTypes() {
        return builder -> builder.deserializerByType(java.math.BigDecimal.class,
            new com.fasterxml.jackson.databind.JsonDeserializer<java.math.BigDecimal>() {
                @Override
                public java.math.BigDecimal deserialize(com.fasterxml.jackson.core.JsonParser parser,
                        com.fasterxml.jackson.databind.DeserializationContext context) throws java.io.IOException {
                    String value = parser.getText();
                    if ((!parser.currentToken().isNumeric() && !parser.hasToken(com.fasterxml.jackson.core.JsonToken.VALUE_STRING))
                            || !value.matches("(?:0|[1-9][0-9]{0,9})(?:[.][0-9]{1,2})?")) {
                        return context.reportInputMismatch(java.math.BigDecimal.class, "Invalid decimal amount");
                    }
                    return new java.math.BigDecimal(value);
                }
            }).postConfigurer(mapper -> {
            // Preserve decimal strings for money, but require an integer token for version.
            mapper.coercionConfigFor(LogicalType.Integer)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
            mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        });
    }
}
