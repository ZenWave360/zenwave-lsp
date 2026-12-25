package io.zenwave360.lsp.jvm

import com.google.gson.JsonParser
import com.google.gson.TypeAdapter
import com.google.gson.annotations.JsonAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter

/** A result that is sent as it is written. LSP4J leaves out the null properties of a `JsonElement`, which some results have to have. */
@JsonAdapter(JsonText.Adapter::class)
class JsonText(val json: String) {
    internal class Adapter : TypeAdapter<JsonText>() {
        override fun write(out: JsonWriter, value: JsonText) {
            out.jsonValue(value.json)
        }

        override fun read(reader: JsonReader) = JsonText(JsonParser.parseReader(reader).toString())
    }
}
