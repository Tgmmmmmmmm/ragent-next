package dev.ragent.next.chat;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

final class StrictBooleanDeserializer extends ValueDeserializer<Boolean> {

	@Override
	public Boolean deserialize(JsonParser parser, DeserializationContext context)
			throws JacksonException {
		if (parser.hasToken(JsonToken.VALUE_TRUE)) {
			return Boolean.TRUE;
		}
		if (parser.hasToken(JsonToken.VALUE_FALSE)) {
			return Boolean.FALSE;
		}
		return (Boolean) context.handleUnexpectedToken(Boolean.class, parser);
	}
}
