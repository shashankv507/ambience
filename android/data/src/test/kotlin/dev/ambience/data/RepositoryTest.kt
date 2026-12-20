package dev.ambience.data

import dev.ambience.dsp.Chain
import dev.ambience.dsp.Roles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    // Minimal room_profile document in the Python envelope format.
    private val profileJson = """
        {"format":"ambience","schema_version":1,"kind":"room_profile","data":{
          "name":"Drum room","created_utc":"2026-12-19T10:00:00+00:00",
          "correction":{"name":"room_correction","preamp_db":0.0,"filters":[
            {"kind":"peaking","fc":63.0,"gain_db":-8.0,"q":9.0,"order":2,"enabled":true}],"meta":{}},
          "measured":{"freqs":[20.0,20000.0],"magnitude_db":[0.0,0.0],"phase_rad":null,"meta":{}},
          "target_db":[0.0,0.0],
          "predicted":{"freqs":[20.0,20000.0],"magnitude_db":[0.0,0.0],"phase_rad":null,"meta":{}},
          "report":{"findings":[{"kind":"room_mode","title":"Boom at 63 Hz","detail":"x","severity":"warning",
            "frequency_hz":63.0,"value":9.0,"suggestion":null,"data":{}}],"metrics":{}},
          "fit_metrics":{"peak_rms_before_db":2.0},"positions":4,"constraints":{},"unknown_future_field":1}}
    """.trimIndent()

    @Test
    fun persistsAcrossInstances() {
        val repo = AmbienceRepository(tmp.root)
        val p = repo.importProfile(profileJson)
        repo.updateSetup("bluetooth:AA") { it.copy(profileId = p.id, correctionStrength = 0.6) }
        val custom = repo.duplicateStyle(BuiltInStyles.all[2], "My bass").withGraphicGains(List(10) { 1.0 })
        repo.saveStyle(custom)

        val again = AmbienceRepository(tmp.root)
        assertEquals(0.6, again.state.value.setupFor("bluetooth:AA").correctionStrength, 0.0)
        assertEquals("Drum room", again.profile(p.id)!!.doc.name)
        assertEquals(10, again.style(custom.id).filters.filters.size)
    }

    @Test
    fun deletingProfileClearsSetups() {
        val repo = AmbienceRepository(tmp.root)
        val p = repo.importProfile(profileJson)
        repo.updateSetup("dev") { it.copy(profileId = p.id) }
        repo.deleteProfile(p.id)
        assertNull(repo.state.value.setupFor("dev").profileId)
    }

    @Test
    fun resolverOrdersLayersAndAppliesStrength() {
        val repo = AmbienceRepository(tmp.root)
        val p = repo.importProfile(profileJson)
        val setup = DeviceSetup("bass", p.id, true, 0.5, protectionHz = 35.0)
        val chain = SetupResolver.resolve(repo.state.value, setup, repo.style("bass"), repo.profile(p.id))
        assertEquals(listOf(Roles.PROTECTION, Roles.CORRECTION, Roles.STYLE), chain.layers.map { it.role })
        val curve = Chain.combine(chain, doubleArrayOf(63.0))
        assertTrue(curve.layerCurves.getValue("Room correction")[0] in -4.5..-3.5)
    }

    @Test
    fun toneLayerFollowsCorrectionWithItsOwnStrength() {
        val repo = AmbienceRepository(tmp.root)
        val tone = ""","tone":{"filters":{"name":"tone_correction","preamp_db":0.0,"filters":[
            {"kind":"peaking","fc":3000.0,"gain_db":-4.0,"q":1.5,"order":2,"enabled":true}],"meta":{}},
            "measured":{"freqs":[20.0,20000.0],"magnitude_db":[0.0,0.0]},"target_db":[0.0,0.0],
            "predicted":{"freqs":[20.0,20000.0],"magnitude_db":[0.0,0.0]},"metrics":{"rms_after_db":0.5}}}}"""
        val p = repo.importProfile(profileJson.removeSuffix("}}") + tone)
        val setup = DeviceSetup("flat", p.id, correctionStrength = 1.0, toneStrength = 0.5)
        val chain = SetupResolver.resolve(repo.state.value, setup, repo.style("flat"), repo.profile(p.id))
        assertEquals(listOf("Room correction", "Tone correction"), chain.layers.filter { it.role == Roles.CORRECTION }.map { it.name })
        assertEquals(-2.0, Chain.combine(chain, doubleArrayOf(3000.0)).layerCurves.getValue("Tone correction")[0], 0.05)
        val off = SetupResolver.resolve(repo.state.value, setup.copy(toneEnabled = false), repo.style("flat"), repo.profile(p.id))
        assertEquals(0.0, Chain.combine(off, doubleArrayOf(3000.0)).layerCurves.getValue("Tone correction")[0], 1e-9)
        // Profiles from before the tone layer resolve without one.
        val old = repo.importProfile(profileJson)
        assertNull(repo.profile(old.id)!!.doc.tone)
        assertTrue(SetupResolver.resolve(repo.state.value, setup.copy(profileId = old.id), repo.style("flat"), repo.profile(old.id))
            .layers.none { it.name == "Tone correction" })
    }
}
