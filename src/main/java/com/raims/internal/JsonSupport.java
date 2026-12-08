package com.raims.internal;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.raims.ApiResponse;
import com.raims.exception.UnexpectedResponseException;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.regex.Pattern;

/** Strict JSON parsing and structural contract validation. */
public final class JsonSupport {
    private JsonSupport() {}

    public static JsonElement parse(String text) {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement value = read(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IllegalArgumentException("Trailing JSON content.");
            return value;
        } catch (IOException | NumberFormatException error) {
            throw new IllegalArgumentException("Invalid JSON content.");
        }
    }

    private static JsonElement read(JsonReader reader, int depth) throws IOException {
        if (depth > 100) throw new IllegalArgumentException("JSON content is nested too deeply.");
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                JsonObject object = new JsonObject(); reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (object.has(name)) throw new IllegalArgumentException("Duplicate JSON property.");
                    object.add(name, read(reader, depth + 1));
                }
                reader.endObject(); return object;
            case BEGIN_ARRAY:
                JsonArray array = new JsonArray(); reader.beginArray();
                while (reader.hasNext()) array.add(read(reader, depth + 1));
                reader.endArray(); return array;
            case STRING: return new JsonPrimitive(reader.nextString());
            case BOOLEAN: return new JsonPrimitive(reader.nextBoolean());
            case NULL: reader.nextNull(); return JsonNull.INSTANCE;
            case NUMBER:
                String token = reader.nextString();
                if (token.length() > 1024) throw new IllegalArgumentException("JSON number exceeds the supported length.");
                BigDecimal number = new BigDecimal(token);
                if (Math.abs((long) number.scale()) > 10000) throw new IllegalArgumentException("JSON number exceeds the supported scale.");
                return new JsonPrimitive(number);
            default: throw new IllegalArgumentException("Invalid JSON content.");
        }
    }

    public static void validate(JsonElement value, JsonObject schema, JsonObject schemas, ApiResponse response) {
        if (!matches(value, schema, schemas, 0, false)) {
            throw new UnexpectedResponseException("The API response does not match the published structure.", response);
        }
    }

    static void validateRequest(JsonObject value, JsonObject schema, JsonObject schemas) {
        if (!matches(value, schema, schemas, 0, false)) {
            throw new IllegalArgumentException("Request body fields do not match the published JSON structure.");
        }
    }

    private static boolean matches(JsonElement value, JsonObject schema, JsonObject schemas, int depth, boolean compareValues) {
        if (depth > 100) return false;
        if (schema.has("$ref")) {
            String ref = schema.get("$ref").getAsString();
            if (!ref.startsWith("#/components/schemas/")) return false;
            JsonElement target = schemas.get(ref.substring("#/components/schemas/".length()).replace("~1", "/").replace("~0", "~"));
            if (target == null || !matches(value, target.getAsJsonObject(), schemas, depth + 1, compareValues)) return false;
        }
        if (schema.has("not") && matches(value, schema.getAsJsonObject("not"), schemas, depth + 1, true)) return false;
        if (compareValues && schema.has("const") && !equalsJsonScalar(value, schema.get("const"))) return false;
        for (String composition : new String[] {"anyOf", "oneOf"}) {
            if (schema.has(composition)) {
                JsonArray alternatives = schema.getAsJsonArray(composition);
                boolean compareBranches = compareValues || hasSeveralNonNullAlternatives(alternatives);
                boolean matched = false;
                for (JsonElement variant : alternatives) {
                    if (!matches(value, variant.getAsJsonObject(), schemas, depth + 1, compareBranches)) continue;
                    if (matched && composition.equals("oneOf")) return false;
                    matched = true;
                }
                if (!matched) return false;
            }
        }
        if (schema.has("allOf")) {
            for (JsonElement variant : schema.getAsJsonArray("allOf")) {
                if (!matches(value, variant.getAsJsonObject(), schemas, depth + 1, compareValues)) return false;
            }
        }
        boolean nullable = schema.has("nullable") && schema.get("nullable").getAsBoolean();
        String type = null;
        if (schema.has("type")) {
            JsonElement types = schema.get("type");
            if (types.isJsonArray()) {
                for (JsonElement child : types.getAsJsonArray()) {
                    String candidate = child.getAsString();
                    if (candidate.equals("null")) nullable = true; else type = candidate;
                }
            } else type = types.getAsString();
        }
        if (value == null || value.isJsonNull()) return nullable || "null".equals(type) || type == null;
        if ("object".equals(type) || type == null && value.isJsonObject()) {
            if (!value.isJsonObject()) return false;
            JsonObject object = value.getAsJsonObject();
            if (schema.has("required")) {
                for (JsonElement field : schema.getAsJsonArray("required")) {
                    String name = field.getAsString();
                    if (object.has(name)) continue;
                    return false;
                }
            }
            JsonObject properties = schema.has("properties") ? schema.getAsJsonObject("properties") : new JsonObject();
            for (Map.Entry<String, JsonElement> field : object.entrySet()) {
                JsonObject child = properties.has(field.getKey()) ? properties.getAsJsonObject(field.getKey()) : null;
                if (child == null && schema.has("additionalProperties") && schema.get("additionalProperties").isJsonObject()) {
                    child = schema.getAsJsonObject("additionalProperties");
                }
                if (child != null && !matches(field.getValue(), child, schemas, depth + 1, compareValues)) return false;
            }
            return true;
        }
        if ("array".equals(type) || type == null && value.isJsonArray()) {
            if (!value.isJsonArray()) return false;
            JsonObject child = schema.has("items") ? schema.getAsJsonObject("items") : new JsonObject();
            for (JsonElement item : value.getAsJsonArray()) if (!matches(item, child, schemas, depth + 1, compareValues)) return false;
            return true;
        }
        if (!value.isJsonPrimitive()) return false;
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (compareValues && primitive.isString() && !matchesString(primitive.getAsString(), schema)) return false;
        if (type == null) return true;
        if (type.equals("string")) return primitive.isString();
        if (type.equals("boolean")) return primitive.isBoolean();
        if (type.equals("number")) return primitive.isNumber();
        if (type.equals("integer")) {
            if (!primitive.isNumber()) return false;
            try { primitive.getAsBigDecimal().longValueExact(); return true; }
            catch (ArithmeticException | NumberFormatException error) { return false; }
        }
        return false;
    }

    private static boolean hasSeveralNonNullAlternatives(JsonArray alternatives) {
        int count = 0;
        for (JsonElement alternative : alternatives) {
            JsonElement type = alternative.getAsJsonObject().get("type");
            if (!new JsonPrimitive("null").equals(type) && ++count > 1) return true;
        }
        return false;
    }

    private static boolean equalsJsonScalar(JsonElement left, JsonElement right) {
        if (left.isJsonPrimitive() && left.getAsJsonPrimitive().isNumber()
                && right.isJsonPrimitive() && right.getAsJsonPrimitive().isNumber()) {
            return left.getAsBigDecimal().compareTo(right.getAsBigDecimal()) == 0;
        }
        return left.equals(right);
    }

    private static boolean matchesString(String value, JsonObject schema) {
        if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").getAsString()).matcher(value).find()) return false;
        if (schema.has("format") && "uri".equals(schema.get("format").getAsString())) {
            // Match the server's trimming before checking a redirect URI.
            value = value.replaceFirst("^[\\x{0009}-\\x{000D}\\p{Z}\\x{0085}]+|[\\x{0009}-\\x{000D}\\p{Z}\\x{0085}]+$", "");
            try {
                if (!new URI(value).isAbsolute()) return false;
            } catch (URISyntaxException error) {
                return false;
            }
        }
        return !schema.has("maxLength") || value.length() <= schema.get("maxLength").getAsInt();
    }
}
