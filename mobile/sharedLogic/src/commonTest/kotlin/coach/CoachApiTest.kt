package coach

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class CoachApiTest {
    private fun answering(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        CoachApi(HttpClient(MockEngine { respond(body, status) }), "http://coach")

    @Test
    fun readsTheStravaSource() = runTest {
        val health = answering("""{"ok":true,"strava_source":"mcp","strava_mcp_connected":true,"new_field":1}""").health()
        assertEquals("mcp", health.stravaSource)
        assertTrue(health.stravaMcpConnected)
    }

    @Test
    fun olderServersHaveNoSource() = runTest {
        assertNull(answering("""{"ok":true,"strava_connected":true}""").health().stravaSource)
    }

    @Test
    fun switchesTheSource() = runTest {
        val api = CoachApi(HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            assertEquals("/api/debug/strava/source", request.url.encodedPath)
            assertEquals("""{"source":"rest"}""", request.body.toByteArray().decodeToString())
            respond("""{"source":"rest"}""")
        }), "http://coach")
        assertEquals("rest", api.setStravaSource("rest"))
    }

    @Test
    fun aRefusedSwitchIsAnError() = runTest {
        assertFailsWith<ApiException> { answering("""{"error":"connect first"}""", HttpStatusCode.Conflict).setStravaSource("mcp") }
    }

    private val request = CueRequest(
        "w1", sport = Sport.ClassicSki, language = "sv", verdict = Verdict.Ease, reason = "heart rate 168",
        lap = Lap(4, 1_000.0, 342.0, 0.0),
    )

    @Test
    fun sendsCuesInTheServersFormat() = runTest {
        val api = CoachApi(HttpClient(MockEngine { sent ->
            assertEquals(
                """{"workout_id":"w1","sport":"classic_ski","language":"sv","verdict":"ease","reason":"heart rate 168",""" +
                    """"lap":{"index":4,"distance_m":1000.0,"moving_s":342.0,"stopped_s":0.0}}""",
                sent.body.toByteArray().decodeToString(),
            )
            respond("""{"text":"Lätta lite."}""")
        }), "http://coach")
        assertEquals("Lätta lite.", api.cue(request))
    }

    @Test
    fun aLateOrFailedCueIsNull() = runTest {
        assertNull(answering("", HttpStatusCode.NoContent).cue(request))
        assertNull(answering("oops", HttpStatusCode.InternalServerError).cue(request))
        assertNull(CoachApi(HttpClient(MockEngine { throw IllegalStateException("offline") }), "http://coach").cue(request))
    }

    @Test
    fun readsPlannedSessions() = runTest {
        val session = answering(
            """{"sessions":[{"id":"a","date":"2027-01-02","sport":"run","title":"Threshold","steps":[""" +
                """{"name":"Warm up","end":{"type":"time","value":600},"rest":false,"cue":"Easy"},""" +
                """{"name":"Fast","end":{"type":"lap"},"hr":{"min":150,"max":160},"gear":"diagonal"}]}]}""",
        ).sessions("2027-01-01", "2027-01-07").single()
        assertEquals(Measure(MeasureType.Time, 600.0), session.steps[0].end)
        assertEquals(Target(150.0, 160.0), session.steps[1].hr)
        assertEquals(Gear.Diagonal, session.steps[1].gear)
    }

    @Test
    fun anOldServerIsExplainedAndTheWorkoutIsKept() = runTest {
        val saved = mutableMapOf<String, String>()
        val outbox = Outbox(object : Settings {
            override fun get(key: String) = saved[key]
            override fun set(key: String, value: String) { saved[key] = value }
        })
        outbox.add("w1", WorkoutUpload(null, Sport.Run, "a", "b", 1.0, 2.0, emptyList(), emptyList()))
        val error = outbox.send { id, workout -> answering("""{"detail":"Not Found"}""", HttpStatusCode.NotFound).uploadWorkout(id, workout, "en") }
        assertTrue("needs an update" in explain(error!!))
        assertEquals(setOf("w1"), outbox.waiting)
        assertNull(outbox.send { id, workout -> answering("{}").uploadWorkout(id, workout, "en") })
        assertTrue(outbox.waiting.isEmpty())
    }

    @Test
    fun listsWorkoutsWithAndWithoutAnAnalysis() = runTest {
        val list = answering(
            """{"workouts":[
            {"id":"a","sport":"classic_ski","started_at":"2026-12-30T15:00:00Z","distance_m":7500,"moving_s":3900,"laps":[],"cues":[],
             "has_recording":true,"analysis":{"status":"ready","headline":"Steady","to_plan":"partly"}},
            {"id":"b","sport":"run","started_at":"2026-12-29T15:00:00Z","distance_m":1,"moving_s":1,"laps":[],"analysis":null},
            {"id":"c","sport":"run","started_at":"2026-12-28T15:00:00Z","distance_m":1,"moving_s":1,"laps":[]}]}""",
        ).workouts()
        assertEquals(ToPlan.Partly, list[0].analysis?.toPlan)
        assertEquals("Steady", list[0].analysis?.headline)
        assertNull(list[1].analysis)
        assertNull(list[2].analysis)
    }

    @Test
    fun readsAnAnalysisWithATechniqueItDoesNotKnow() = runTest {
        val analysis = answering(
            """{"workout_id":"a","status":"ready","to_plan":"yes","headline":"h","spoken":"s","text":"t","technique_covers":0.4,
            "techniques":[{"gear":"double_poling","moving_s":600,"distance_m":1000},{"gear":"skating","moving_s":1,"distance_m":2}],
            "marks":[{"at_s":4,"text":"x"}]}""",
        ).analysis("a")!!
        assertEquals(listOf(Gear.DoublePoling, null), analysis.techniques.map { it.gear })
        assertEquals(0.4, analysis.techniqueCovers)
        assertTrue(!analysis.running && !analysis.failed)
    }

    @Test
    fun aMissingAnalysisIsNotAnError() = runTest {
        assertNull(answering("""{"error":"not found"}""", HttpStatusCode.NotFound).analysis("a"))
    }

    @Test
    fun anOlderServerCannotAnalyse() = runTest {
        val error = assertFailsWith<ApiException> { answering("{}", HttpStatusCode.NotFound).analyse("a") }
        assertTrue("needs an update" in explain(error))
    }

    @Test
    fun theUploadTellsTheLanguageOfTheAnalysis() = runTest {
        val api = CoachApi(HttpClient(MockEngine { request ->
            assertEquals("sv", request.headers["Accept-Language"])
            respond("{}")
        }), "http://coach")
        api.uploadWorkout("w", WorkoutUpload(null, Sport.Run, "2026-12-30T15:00:00Z", "2026-12-30T16:00:00Z", 1.0, 1.0, emptyList(), emptyList()), "sv")
    }
}
