/*  Copyright (C) 2026 Dany Mestas

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.externalservices.endurain

import nodomain.freeyourgadget.gadgetbridge.test.TestBase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bodies are the ones Endurain v0.19.3, v0.20.0 and v0.21 answer; each test names the version it covers. */
class EndurainApiClientTest : TestBase() {
    private companion object {
        const val UUID = "3b241101-e2bb-4255-8caf-4136c566a962"
        const val ACTIVITY_UUID = "0191e6a4-8f3a-7c2e-9d41-5b6c7d8e9f01"
    }

    @Test
    fun theRoutesFollowTheVersionTheServerReports() {
        assertFalse(EndurainApiClient.usesResourceRoutes("v0.19.3"))
        assertFalse(EndurainApiClient.usesResourceRoutes("0.19.4"))
        assertFalse(EndurainApiClient.usesResourceRoutes("v0.9.0"))
        assertTrue(EndurainApiClient.usesResourceRoutes("v0.20.0-beta1"))
        assertTrue(EndurainApiClient.usesResourceRoutes("v0.20.0"))
        assertTrue(EndurainApiClient.usesResourceRoutes("v0.21.0"))
        assertTrue(EndurainApiClient.usesResourceRoutes("v1.0.0"))
        assertFalse(EndurainApiClient.usesResourceRoutes("unknown"))
        assertFalse(EndurainApiClient.usesResourceRoutes(""))
    }

    @Test
    fun theSignInFollowsTheVersionTheServerReports() {
        assertFalse(EndurainApiClient.usesSignInSteps("v0.19.3"))
        assertFalse(EndurainApiClient.usesSignInSteps("v0.20.2"))
        assertFalse(EndurainApiClient.usesSignInSteps("0.20.0"))
        assertTrue(EndurainApiClient.usesSignInSteps("v0.21.0-beta1"))
        assertTrue(EndurainApiClient.usesSignInSteps("v0.21.0"))
        assertTrue(EndurainApiClient.usesSignInSteps("v0.22.0-beta1"))
        assertTrue(EndurainApiClient.usesSignInSteps("v1.0.0"))
        assertFalse(EndurainApiClient.usesSignInSteps("unknown"))
        assertFalse(EndurainApiClient.usesSignInSteps(""))
    }

    @Test
    fun onlyAnIntegerIdIsOneFromBefore021() {
        assertTrue(EndurainApiClient.isLegacyId("7"))
        assertTrue(EndurainApiClient.isLegacyId("12345"))
        assertFalse(EndurainApiClient.isLegacyId(UUID))
        assertFalse(EndurainApiClient.isLegacyId(""))
        assertFalse(EndurainApiClient.isLegacyId("-1"))
        // Nothing is known of a server that has not been asked for its version.
        assertEquals(null, EndurainApiClient.isOutdatedIdOnKnownServer("https://never-asked.invalid", "7"))
    }

    /** A page of `GET /api/v1/activities` on v0.21, searched for the activity a workout became. */
    @Test
    fun anActivityIsFoundAgainByItsStart() {
        // 2026-03-01T08:00:00Z
        val start = 1_772_352_000_000L
        val page = """{"items":[""" +
            """{"id":"$UUID","start_time":"2026-03-01T07:30:00Z","media":[]},""" +
            """{"id":"$ACTIVITY_UUID","start_time":"2026-03-01T08:00:01+00:00",""" +
            """"media":[{"id":"m-1","activity_id":"$ACTIVITY_UUID","media_type":"photo","url":"/x"}]}""" +
            """],"total":2,"page":1,"num_records":200,"next":null}"""
        assertEquals(
            EndurainActivitySearch.Found(ACTIVITY_UUID, listOf("m-1")),
            EndurainApiClient.activityStartingAt(page, start)
        )
        // A start without an offset is UTC.
        assertEquals(
            EndurainActivitySearch.Found(UUID, emptyList()),
            EndurainApiClient.activityStartingAt(
                """{"items":[{"id":"$UUID","start_time":"2026-03-01T08:00:00","media":[]}]}""", start
            )
        )
        // Further away than a minute is another workout.
        assertEquals(
            EndurainActivitySearch.NotFound,
            EndurainApiClient.activityStartingAt(
                """{"items":[{"id":"$UUID","start_time":"2026-03-01T08:02:00Z","media":[]}]}""", start
            )
        )
        assertEquals(EndurainActivitySearch.NotFound, EndurainApiClient.activityStartingAt("""{"items":[]}""", start))
    }

    @Test
    fun theIdentityProvidersAreAnArrayUpTo020AndAPageFrom021() {
        val provider = EndurainIdentityProvider(UUID, "Authentik", "authentik")
        assertEquals(
            listOf(EndurainIdentityProvider("1", "Authentik", "authentik")),
            EndurainApiClient.parseIdentityProviders("""[{"id":1,"name":"Authentik","slug":"authentik"}]""", false)
        )
        assertEquals(
            listOf(provider),
            EndurainApiClient.parseIdentityProviders(
                """{"items":[{"id":"$UUID","name":"Authentik","slug":"authentik","icon":"authentik",""" +
                    """"icon_uploaded":false}],"total":1,"page":1,"num_records":200,"next":null}""",
                true
            )
        )
        assertEquals(
            emptyList<EndurainIdentityProvider>(),
            EndurainApiClient.parseIdentityProviders("""{"items":[],"total":0,"page":1,"num_records":200,"next":null}""", true)
        )
    }

    @Test
    fun aRedirectIsAllowedOnlyAsListedWithTheSchemeInAnyCase() {
        val allowed = listOf("com.endurain.endurain:/auth/sso/callback", "Nodomain-Gadgetbridge://endurain/oauth/callback")
        assertTrue(EndurainApiClient.isRedirectAllowed(allowed, "nodomain-gadgetbridge://endurain/oauth/callback"))
        assertFalse(EndurainApiClient.isRedirectAllowed(allowed, "nodomain-gadgetbridge://ENDURAIN/oauth/callback"))
        assertFalse(EndurainApiClient.isRedirectAllowed(allowed, "nodomain-gadgetbridge://endurain/oauth/callback?x=1"))
        assertFalse(EndurainApiClient.isRedirectAllowed(listOf("com.endurain.endurain:/auth/sso/callback"),
            "nodomain-gadgetbridge://endurain/oauth/callback"))
        assertFalse(EndurainApiClient.isRedirectAllowed(emptyList(), "nodomain-gadgetbridge://endurain/oauth/callback"))
    }

    @Test
    fun theIdempotencyKeyIsQuotedFrom022() {
        val key = "gadgetbridge-" + "ab".repeat(32)
        assertEquals(key, EndurainApiClient.idempotencyKeyHeaderOf(key, "v0.20.2"))
        assertEquals(key, EndurainApiClient.idempotencyKeyHeaderOf(key, "v0.21.0"))
        assertEquals(key, EndurainApiClient.idempotencyKeyHeaderOf(key, null))
        assertEquals("\"$key\"", EndurainApiClient.idempotencyKeyHeaderOf(key, "v0.22.0-beta1"))
        assertEquals("\"$key\"", EndurainApiClient.idempotencyKeyHeaderOf(key, "v1.0.0"))
    }

    @Test
    fun anUploadRefusedWhileTheServerIsBusyIsRetriedQuietly() {
        assertTrue(EndurainApiClient.isBusy(409))
        assertTrue(EndurainApiClient.isBusy(429))
        assertFalse(EndurainApiClient.isBusy(413))
        assertFalse(EndurainApiClient.isBusy(415))
        assertFalse(EndurainApiClient.isBusy(500))
        assertFalse(EndurainApiClient.isBusy(null))
    }

    @Test
    fun aNameIsSentAs021TakesIt() {
        assertEquals("Morning run", EndurainApiClient.displayNameOf("  Morning run "))
        // Direction controls go, the letters of a right-to-left name stay.
        assertEquals("ריצה", EndurainApiClient.displayNameOf("\u200fריצה\u200e"))
        assertEquals("ab", EndurainApiClient.displayNameOf("a\u0000b"))
        assertEquals(null, EndurainApiClient.displayNameOf("   "))
        assertEquals(null, EndurainApiClient.displayNameOf("\u202e"))
        assertEquals(null, EndurainApiClient.displayNameOf(null))
        assertEquals(250, EndurainApiClient.displayNameOf("x".repeat(300))?.length)
        // Cut by character, never inside a surrogate pair.
        val emoji = "\uD83C\uDFC3"
        val cut = EndurainApiClient.displayNameOf(emoji.repeat(300))!!
        assertEquals(250, cut.codePointCount(0, cut.length))
        assertTrue(cut.endsWith(emoji))
    }

    @Test
    fun onlyAnHttpsProviderLogoutPageIsOpened() {
        assertEquals(
            "https://idp.example/logout?id_token_hint=x",
            EndurainApiClient.idpLogoutUrlOf("""{"idp_logout_url":"https://idp.example/logout?id_token_hint=x"}""")
        )
        assertEquals(null, EndurainApiClient.idpLogoutUrlOf("""{"idp_logout_url":null}"""))
        assertEquals(null, EndurainApiClient.idpLogoutUrlOf("""{"idp_logout_url":"intent://x"}"""))
        assertEquals(null, EndurainApiClient.idpLogoutUrlOf("""{"idp_logout_url":"http://idp.example/logout"}"""))
        assertEquals(null, EndurainApiClient.idpLogoutUrlOf("""{"message":"Logout successful"}"""))
        assertEquals(null, EndurainApiClient.idpLogoutUrlOf(null))
    }

    @Test
    fun aJobIsReadWhereTheServerSaysOnlyOnTheSameServer() {
        val base = "https://endurain.example:8443"
        assertEquals("$base/api/v1/jobs/$UUID", EndurainApiClient.jobLocationOf(base, "/api/v1/jobs/$UUID"))
        assertEquals("$base/api/v1/jobs/$UUID", EndurainApiClient.jobLocationOf(base, "$base/api/v1/jobs/$UUID"))
        assertEquals(null, EndurainApiClient.jobLocationOf(base, "https://elsewhere.example/api/v1/jobs/$UUID"))
        assertEquals(null, EndurainApiClient.jobLocationOf(base, "http://endurain.example:8443/api/v1/jobs/$UUID"))
        assertEquals(null, EndurainApiClient.jobLocationOf(base, "//elsewhere.example/api/v1/jobs/$UUID"))
        assertEquals(null, EndurainApiClient.jobLocationOf(base, "jobs/$UUID"))
        assertEquals(null, EndurainApiClient.jobLocationOf(base, null))
    }

    @Test
    fun aRetryAfterIsKeptWithinBounds() {
        assertEquals(2_000L, EndurainApiClient.retryAfterMillisOf("2"))
        assertEquals(1_000L, EndurainApiClient.retryAfterMillisOf("0"))
        assertEquals(30_000L, EndurainApiClient.retryAfterMillisOf("3600"))
        assertEquals(null, EndurainApiClient.retryAfterMillisOf("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertEquals(null, EndurainApiClient.retryAfterMillisOf(null))
    }

    @Test
    fun aRefreshRefusedForGoodEndsTheSession() {
        fun ended(status: Int?, type: String? = null, detail: String? = null) =
            EndurainApiClient.isSessionEnded(status, EndurainLoginResponse(type = type, detail = detail))
        // v0.21: every refusal of /auth/refresh.
        assertTrue(ended(401, "urn:endurain:error:session-ended", "The session has ended. Sign in again."))
        // v0.20.2: an invalid, expired or reused refresh token, as its problem document types it.
        assertTrue(ended(401, "urn:endurain:error:unauthorized", "Invalid refresh token"))
        // Before 0.20: a bare FastAPI detail.
        assertTrue(ended(401, detail = "Invalid refresh token"))
        // Not about the session: other problems, other statuses, a bare 401 from a proxy.
        assertFalse(ended(401, "urn:endurain:error:invalid-token", "Token expired"))
        assertFalse(ended(429, "urn:endurain:error:too-many-requests", "Slow down"))
        assertFalse(ended(500, detail = "Internal Server Error"))
        assertFalse(ended(401))
        assertFalse(EndurainApiClient.isSessionEnded(401, null))
        assertFalse(EndurainApiClient.isSessionEnded(null, null))
    }

    @Test
    fun anUploadJobNamesTheActivityOnceItCompletes() {
        fun outcome(json: String) = EndurainApiClient.jobOutcomeOf(JSONObject(json))
        assertEquals(EndurainJobOutcome.Running, outcome("""{"status":"pending","activity_ids":[]}"""))
        assertEquals(EndurainJobOutcome.Running, outcome("""{"status":"processing","activity_ids":[]}"""))
        assertEquals(
            EndurainJobOutcome.Created("12"),
            outcome("""{"status":"completed","error_code":null,"activity_ids":[12]}""")
        )
        assertEquals(
            EndurainJobOutcome.Failed("processing_failed"),
            outcome("""{"status":"failed","error_code":"processing_failed","activity_ids":[]}""")
        )
        assertEquals(
            EndurainJobOutcome.Failed("no_activities_found"),
            outcome("""{"status":"completed","activity_ids":[]}""")
        )
    }

    /** Bodies of `GET /api/v1/jobs/{id}` on v0.21. */
    @Test
    fun anUploadJobFrom021NamesItsActivityByUuid() {
        fun outcome(json: String) = EndurainApiClient.jobOutcomeOf(JSONObject(json))
        assertEquals(EndurainJobOutcome.Running, outcome("""{"status":"queued","activity_ids":[]}"""))
        assertEquals(EndurainJobOutcome.Running, outcome("""{"status":"running","activity_ids":[]}"""))
        assertEquals(
            EndurainJobOutcome.Created(UUID),
            outcome("""{"id":"0f8fad5b-d9cb-469f-a165-70867728950e","kind":"activity_upload","status":"succeeded","error_code":null,"activity_ids":["$UUID"]}""")
        )
        assertEquals(
            EndurainJobOutcome.Failed("no_activities_found"),
            outcome("""{"status":"failed","error_code":"no_activities_found","activity_ids":[]}""")
        )
        assertEquals(
            EndurainJobOutcome.Failed("no_activities_found"),
            outcome("""{"status":"succeeded","activity_ids":[null]}""")
        )
    }

    @Test
    fun anIdIsKeptAsTheServerSentIt() {
        assertEquals("12", EndurainApiClient.idOf(12))
        assertEquals("12", EndurainApiClient.idOf(12L))
        assertEquals(UUID, EndurainApiClient.idOf(UUID))
        assertEquals(null, EndurainApiClient.idOf(null))
        assertEquals(null, EndurainApiClient.idOf(JSONObject.NULL))
        assertEquals(null, EndurainApiClient.idOf(""))
        assertEquals(null, EndurainApiClient.idOf(0))
        assertEquals(null, EndurainApiClient.idOf(1.5))
    }

    @Test
    fun anIdGoesBackAsANumberUpTo020AndAsAStringFrom021() {
        assertEquals(12L, EndurainApiClient.jsonIdOf("12"))
        assertEquals(UUID, EndurainApiClient.jsonIdOf(UUID))
    }

    @Test
    fun anUploadAfterADeletedActivityGetsAKeyOfItsOwn() {
        val fingerprint = "ab".repeat(32)
        assertEquals("gadgetbridge-$fingerprint", EndurainApiClient.idempotencyKeyFor(fingerprint, null))
        assertEquals("gadgetbridge-$fingerprint-after-2", EndurainApiClient.idempotencyKeyFor(fingerprint, "2"))
        assertEquals("gadgetbridge-$fingerprint-after-$UUID", EndurainApiClient.idempotencyKeyFor(fingerprint, UUID))
        assertTrue(EndurainApiClient.idempotencyKeyFor(fingerprint, UUID).length <= 255)
    }

    @Test
    fun theMediaListIsAPageFrom020() {
        val page = """{"items":[{"id":1,"activity_id":7,"media_type":1,"url":"/api/v1/activities/7/media/1/file?t=x"}],""" +
            """"total":1,"page":1,"num_records":200,"next":null}"""
        assertEquals(listOf(EndurainActivityMedia("1", "7")), EndurainApiClient.parseMediaList(page, true))
        assertEquals(
            emptyList<EndurainActivityMedia>(),
            EndurainApiClient.parseMediaList("""{"items":[],"total":0,"page":1,"num_records":200,"next":null}""", true)
        )
    }

    @Test
    fun theMediaListNamesItsEntriesByUuidFrom021() {
        val page = """{"items":[{"id":"$UUID","activity_id":"$ACTIVITY_UUID","media_type":"photo","url":"/x"}],""" +
            """"total":1,"page":1,"num_records":200,"next":null}"""
        assertEquals(listOf(EndurainActivityMedia(UUID, ACTIVITY_UUID)), EndurainApiClient.parseMediaList(page, true))
    }

    @Test
    fun theGearOfAnActivityIsKeptAsAString() {
        val v020 = EndurainApiClient.activityLookupOf(200, """{"id":7,"gear_id":3}""")
        assertEquals("3", (v020 as EndurainActivityLookup.Found).details.gearId)
        assertTrue(v020.details.hasUserContent)
        val none = EndurainApiClient.activityLookupOf(200, """{"id":7,"gear_id":null}""")
        assertEquals(null, (none as EndurainActivityLookup.Found).details.gearId)
    }

    /** A body of `GET /api/v1/activities/{id}` on v0.21. */
    @Test
    fun anActivityFrom021IsReadWithItsNamesAndVersion() {
        val found = EndurainApiClient.activityLookupOf(
            200,
            """{"id":"$ACTIVITY_UUID","name":"Run","activity_type":"trail_run","visibility":"followers",""" +
                """"gear_id":"$UUID","private_notes":null,"hide_map":false,"version":3}"""
        )
        val details = (found as EndurainActivityLookup.Found).details
        assertEquals("trail_run", details.activityType)
        assertEquals("followers", details.visibility)
        assertEquals(UUID, details.gearId)
        assertEquals(3, details.version)
        assertEquals(mapOf("hide_map" to false), details.hideFlags)
        assertTrue(details.hasUserContent)
    }

    @Test
    fun anActivityUpTo020KeepsItsIntegerEnumsAsText() {
        val found = EndurainApiClient.activityLookupOf(
            200, """{"id":7,"name":"Run","activity_type":1,"visibility":0,"version":2}"""
        )
        val details = (found as EndurainActivityLookup.Found).details
        assertEquals("1", details.activityType)
        assertEquals("0", details.visibility)
        assertEquals(2, details.version)
        assertEquals(null, EndurainApiClient.activityLookupOf(200, """{"id":7}""")
            .let { (it as EndurainActivityLookup.Found).details.version })
    }

    @Test
    fun anEnumGoesBackAsANumberUpTo020AndAsANameFrom021() {
        assertEquals(0, EndurainApiClient.jsonEnumOf("0"))
        assertEquals("public", EndurainApiClient.jsonEnumOf("public"))
    }

    @Test
    fun aWriteNamesTheVersionItWasMadeAgainst() {
        assertEquals("\"3\"", EndurainApiClient.ifMatchOf(3))
    }

    @Test
    fun everyActivityTypeCodeHasItsName021() {
        assertEquals("run", EndurainApiClient.activityTypeNameOf(1))
        assertEquals("ride", EndurainApiClient.activityTypeNameOf(4))
        assertEquals("workout", EndurainApiClient.activityTypeNameOf(10))
        assertEquals("snow_shoeing", EndurainApiClient.activityTypeNameOf(44))
        assertEquals("jump_rope", EndurainApiClient.activityTypeNameOf(47))
        assertEquals("workout", EndurainApiClient.activityTypeNameOf(999))
        for (code in 1..47) {
            assertTrue(EndurainApiClient.activityTypeNameOf(code).matches(Regex("[a-z_]+")))
        }
    }

    @Test
    fun anActivityThatIsThereIsFoundWithWhatTheUserWroteOnIt() {
        val found = EndurainApiClient.activityLookupOf(
            200, """{"id":7,"name":"Run","activity_type":1,"description":"Hills","hide_map":true}"""
        )
        assertTrue(found is EndurainActivityLookup.Found)
        val details = (found as EndurainActivityLookup.Found).details
        assertEquals("Hills", details.description)
        assertEquals(mapOf("hide_map" to true), details.hideFlags)
        assertTrue(details.hasUserContent)
    }

    @Test
    fun aMissingActivityIsGoneOnBothVersions() {
        assertEquals(EndurainActivityLookup.Gone, EndurainApiClient.activityLookupOf(200, "null"))
        assertEquals(
            EndurainActivityLookup.Gone,
            EndurainApiClient.activityLookupOf(
                404,
                """{"type":"urn:endurain:error:not-found","title":"Not Found","status":404,"detail":"Activity 1 not found","instance":"/api/v1/activities/1"}"""
            )
        )
    }

    @Test
    fun a404ThatDoesNotNameTheActivitySaysNothingAboutIt() {
        assertEquals(EndurainActivityLookup.Failed, EndurainApiClient.activityLookupOf(404, """{"detail":"Not Found"}"""))
        assertEquals(EndurainActivityLookup.Failed, EndurainApiClient.activityLookupOf(404, "<html>Not Found</html>"))
        assertEquals(EndurainActivityLookup.Failed, EndurainApiClient.activityLookupOf(404, null))
        assertEquals(EndurainActivityLookup.Failed, EndurainApiClient.activityLookupOf(401, """{"detail":"Not authenticated"}"""))
        assertEquals(EndurainActivityLookup.Failed, EndurainApiClient.activityLookupOf(null, null))
    }

    @Test
    fun aDeleteOfAnActivityAlreadyGoneIsRecognisedOnBothVersions() {
        assertTrue(EndurainApiClient.isActivityNotFound(404, """{"detail":"Activity ID 7 for user 1 not found"}"""))
        assertTrue(EndurainApiClient.isActivityNotFound(404, """{"type":"urn:endurain:error:not-found","detail":"Activity with id 7 not found"}"""))
        assertFalse(EndurainApiClient.isActivityNotFound(404, """{"detail":"Not Found"}"""))
        assertFalse(EndurainApiClient.isActivityNotFound(404, """{"detail":"Activity media not found"}"""))
        assertFalse(EndurainApiClient.isActivityNotFound(200, """{"detail":"Activity 7 not found"}"""))
    }

    @Test
    fun theMediaListIsAnArrayOrNullUpTo019() {
        val array = """[{"id":3,"activity_id":7,"media_path":"/app/backend/data/activity_media/7_1.png"}]"""
        assertEquals(listOf(EndurainActivityMedia("3", "7")), EndurainApiClient.parseMediaList(array, false))
        assertEquals(emptyList<EndurainActivityMedia>(), EndurainApiClient.parseMediaList("null", false))
    }
}
