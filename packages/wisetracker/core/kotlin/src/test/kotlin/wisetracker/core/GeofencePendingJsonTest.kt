package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GeofencePendingJsonTest {
  @Test
  fun `a fix writes the four keys and reads back equal`() {
    val fix = TFix(1.5, -2.5, 3.0, 4L)
    val json = GeofencePendingJson.write(fix)
    assertEquals("{\"accuracy\":3,\"lat\":1.5,\"lon\":-2.5,\"timeMs\":4}", json)
    assertEquals(fix, GeofencePendingJson.read(json))
  }

  @Test
  fun `bad values read as null`() {
    assertNull(GeofencePendingJson.read(null))
    assertNull(GeofencePendingJson.read("garbage"))
    assertNull(GeofencePendingJson.read("{\"lat\":1}"))
    assertNull(GeofencePendingJson.read("{\"lat\":999,\"lon\":1,\"accuracy\":1,\"timeMs\":1}"))
    assertNull(GeofencePendingJson.read("{\"lat\":1,\"lon\":1,\"accuracy\":0,\"timeMs\":1}"))
    assertNull(GeofencePendingJson.read("{\"lat\":\"x\",\"lon\":1,\"accuracy\":1,\"timeMs\":1}"))
  }
}
