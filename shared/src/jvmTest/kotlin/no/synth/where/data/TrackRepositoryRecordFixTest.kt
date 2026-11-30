package no.synth.where.data

import no.synth.where.data.geo.LatLng
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackRepositoryRecordFixTest {

    private val shared = mutableListOf<LatLng>()

    private fun repo(): TrackRepository {
        val dir = File(System.getProperty("java.io.tmpdir"), "fix-repo-${System.nanoTime()}")
        dir.mkdirs()
        return TrackRepository(PlatformFile(dir), InMemoryTrackDao())
    }

    private fun recording() = repo().apply { startNewTrack() }

    private fun TrackRepository.fix(accuracyM: Double?, isMock: Boolean = false) =
        recordFix(LatLng(60.0, 10.0), altitude = 100.0, accuracyM = accuracyM, isMock = isMock) { latLng, _, _ -> shared += latLng }

    private fun TrackRepository.points() = currentTrack.value?.points.orEmpty()

    @Test
    fun recordsAndSharesAnAccurateFix() {
        val repo = recording()
        assertTrue(repo.fix(accuracyM = 5.0))
        assertEquals(1, repo.points().size)
        assertEquals(5f, repo.points().single().accuracy)
        assertEquals(100.0, repo.points().single().altitude)
        assertEquals(listOf(LatLng(60.0, 10.0)), shared)
    }

    @Test
    fun acceptsAFixAtTheAccuracyLimit() {
        assertTrue(recording().fix(accuracyM = MAX_FIX_ACCURACY_M))
    }

    @Test
    fun dropsMockInaccurateAndUnknownAccuracyFixes() {
        val repo = recording()
        assertFalse(repo.fix(accuracyM = 5.0, isMock = true))
        assertFalse(repo.fix(accuracyM = MAX_FIX_ACCURACY_M + 0.1))
        assertFalse(repo.fix(accuracyM = null))
        assertFalse(repo.fix(accuracyM = -1.0))
        assertTrue(repo.points().isEmpty())
        assertTrue(shared.isEmpty())
    }

    @Test
    fun sharesButDoesNotRecordWhenNotRecording() {
        val repo = repo()
        assertTrue(repo.fix(accuracyM = 5.0))
        assertTrue(repo.points().isEmpty())
        assertEquals(1, shared.size)
    }
}
