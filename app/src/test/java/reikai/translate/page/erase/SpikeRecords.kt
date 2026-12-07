package reikai.translate.page.erase

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import reikai.translate.page.image.Box

/** A letter as the spike wrote it to its `letters.json`. */
fun spikeLetter(o: JsonObject) = Letter(
    lettering = o.getValue("english").jsonPrimitive.content,
    textBox = spikeBox(o.getValue("text_box")),
    centreX = o.getValue("centre").jsonArray[0].jsonPrimitive.double,
    centreY = o.getValue("centre").jsonArray[1].jsonPrimitive.double,
    bubble = o.getValue("bubble").jsonPrimitive.int,
    lobe = o["lobe"]?.jsonPrimitive?.int ?: 0,
    glyph = o.getValue("glyph").jsonPrimitive.double,
    ownSize = o["own_size"]?.jsonPrimitive?.boolean == true,
)

/** A box as the spike writes one: left, top, right, bottom. */
fun spikeBox(e: JsonElement) = e.jsonArray.map { it.jsonPrimitive.int }.let { Box(it[0], it[1], it[2], it[3]) }
