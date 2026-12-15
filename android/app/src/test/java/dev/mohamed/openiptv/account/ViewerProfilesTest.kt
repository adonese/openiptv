package dev.mohamed.openiptv.account

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerProfilesTest {
    private val issuer = "https://identity.example.test/realms/openiptv"

    @Test
    fun storedHouseholdListRoundTripsOnlyForItsOwnAccount() {
        val owner = "acct-" + "a".repeat(48)
        val profiles = listOf(
            ViewerProfile.MAIN,
            ViewerProfile(id = "p_" + "1".repeat(32), name = "Sara", isKids = false),
            ViewerProfile(id = "p_" + "2".repeat(32), name = "Kids", isKids = true),
        )
        val raw = storedViewerListJson(owner, profiles)
        assertEquals(profiles, parseStoredViewerList(raw, owner))
        // A list written for another account, or a damaged record, is never shown.
        assertNull(parseStoredViewerList(raw, "acct-" + "b".repeat(48)))
        assertNull(parseStoredViewerList("{", owner))
        assertNull(parseStoredViewerList(storedViewerListJson(owner, profiles.drop(1)), owner))
    }

    @Test
    fun primaryViewerKeepsTheOriginalAccountNamespace() {
        val original = accountPersonalizationNamespace(issuer, "subject-1")
        // The pre-viewer namespace was hashed with the literal "primary" profile.
        assertEquals(original, accountPersonalizationNamespace(issuer, "subject-1", "primary"))
        assertEquals(original, accountViewerNamespace(issuer, "subject-1", "default"))
        // Only the fixed default id selects the original namespace.
        assertNotEquals(original, accountViewerNamespace(issuer, "subject-1", "p_0123456789abcdef0123456789abcdef"))
    }

    @Test
    fun otherViewersGetIndependentDeterministicNamespaces() {
        val primary = accountPersonalizationNamespace(issuer, "subject-1")
        val kids = accountViewerNamespace(issuer, "subject-1", "kids-1")
        val guest = accountViewerNamespace(issuer, "subject-1", "guest")
        val otherAccountKids = accountViewerNamespace(issuer, "subject-2", "kids-1")

        assertTrue(kids.isAccountPersonalizationNamespace())
        assertEquals(kids, accountViewerNamespace(issuer, "subject-1", "kids-1"))
        assertEquals(4, setOf(primary, kids, guest, otherAccountKids).size)
        // A viewer literally named "primary" cannot collide with the primary partition.
        assertNotEquals(primary, accountViewerNamespace(issuer, "subject-1", "primary"))
    }

    @Test
    fun viewerIdsAreRestrictedToSafePathSegments() {
        listOf("default", "kids-1", "A_b.9").forEach { assertTrue(it, it.isValidViewerProfileId()) }
        listOf("", "..", ".", "a/b", "a b", "é", "x".repeat(129), "a?b").forEach {
            assertFalse(it, it.isValidViewerProfileId())
        }
        assertThrows(IllegalArgumentException::class.java) {
            accountViewerNamespace(issuer, "subject-1", "../x")
        }
    }

    @Test
    fun parsesTheContractProfileList() {
        val profiles = parseViewerProfileList(
            """{"profiles":[{"id":"default","name":"Main","is_kids":false,"is_default":true},""" +
                """{"id":"k1","name":"Kids","is_kids":true,"is_default":false}]}""",
        )
        assertEquals(
            listOf(
                ViewerProfile("default", "Main", isKids = false),
                ViewerProfile("k1", "Kids", isKids = true),
            ),
            profiles,
        )
    }

    @Test
    fun primaryViewerIsDerivedFromTheDefaultId() {
        val profiles = parseViewerProfileList("""{"profiles":[{"id":"default","name":"Main"},{"id":"k","name":"K"}]}""")
        assertEquals(listOf(true, false), profiles.map(ViewerProfile::isDefault))
        // A child can never claim the primary namespace, and Main cannot disclaim it.
        listOf(
            """{"profiles":[{"id":"default","name":"Main"},{"id":"p_1","name":"Kid","is_default":true}]}""",
            """{"profiles":[{"id":"default","name":"Main","is_default":false}]}""",
            """{"profiles":[{"id":"p_1","name":"Kid"}]}""",
        ).forEach { body ->
            assertThrows(body, ViewerProfileResponseException::class.java) { parseViewerProfileList(body) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ViewerProfile("p_1", "Kid", isKids = true, isDefault = true)
        }
    }

    @Test
    fun rejectsMalformedProfileLists() {
        listOf(
            "not json",
            """{"items":[]}""",
            """{"profiles":[{"id":"a","name":"A","is_default":true},{"id":"b","name":"B","is_default":true}]}""",
            """{"profiles":[{"id":"a","name":"A"},{"id":"a","name":"B"}]}""",
            """{"profiles":[{"id":"a/b","name":"A"}]}""",
            """{"profiles":[{"id":"a","name":""}]}""",
            """{"profiles":[{"id":"a","name":"A","is_kids":"yes"}]}""",
        ).forEach { body ->
            assertThrows(body, ViewerProfileResponseException::class.java) { parseViewerProfileList(body) }
        }
        assertThrows(ViewerProfileResponseException::class.java) { parseViewerProfileBody("<html>") }
    }

    @Test
    fun requestBodiesMatchTheContract() {
        val create = JSONObject(viewerProfileCreateBody("Kids", isKids = true))
        assertEquals(setOf("name", "is_kids"), create.keys().asSequence().toSet())
        assertEquals("Kids", create.getString("name"))
        assertTrue(create.getBoolean("is_kids"))
        // is_kids is immutable after creation, so a rename sends only the name.
        assertEquals(setOf("name"), JSONObject(viewerProfileRenameBody("New name")).keys().asSequence().toSet())
    }

    @Test
    fun normalizesViewerNames() {
        assertEquals("Ada Lovelace", normalizedViewerName("  Ada   Lovelace "))
        assertNull(normalizedViewerName("   "))
        assertNull(normalizedViewerName("x".repeat(MAX_VIEWER_NAME_CHARS + 1)))
        assertNull(normalizedViewerName("bad\u0007name"))
    }

    @Test
    fun storedSelectionIsBoundToItsAccountOwner() {
        val owner = accountPersonalizationNamespace(issuer, "subject-1")
        val kids = ViewerProfile("k1", "Kids", isKids = true)
        val restored = StoredViewerSelection.fromJson(StoredViewerSelection(owner, kids).toJson())
        assertEquals(StoredViewerSelection(owner, kids), restored)
        assertNull(
            StoredViewerSelection.fromJson(
                """{"owner_namespace":"subject-1","id":"k1","name":"K","is_kids":true,"is_default":false}""",
            ),
        )
        assertNull(StoredViewerSelection.fromJson("garbage"))
        // A stored child that claims to be primary falls back instead of reaching Main's data.
        assertNull(
            StoredViewerSelection.fromJson(
                """{"owner_namespace":"$owner","id":"k1","name":"K","is_kids":false,"is_default":true}""",
            ),
        )
    }

    @Test
    fun displayedListAlwaysContainsTheActiveViewerWithPrimaryFirst() {
        val kids = ViewerProfile("k1", "Kids", isKids = true)
        val state = ViewerProfilesState(available = true, active = kids, profiles = listOf(ViewerProfile.MAIN))
        assertEquals(listOf(ViewerProfile.MAIN, kids), state.displayed)
    }

    @Test
    fun deletedViewerErrorsAreSpecific() {
        val missing = AccountCatalogHttpException(404, retryable = false, errorCode = "profile_not_found")
        assertEquals("That viewer no longer exists.", viewerProfileErrorMessage(missing, "switching"))
        val unavailable = AccountCatalogHttpException(404, retryable = false)
        assertEquals(
            "Viewer profiles are not available on this server yet.",
            viewerProfileErrorMessage(unavailable, "loading viewers"),
        )
    }

    @Test
    fun viewerSelectorCoversTrustedCatalogRoutesExceptProfileManagement() {
        val config = testAuthConfig()
        val base = config.catalogBaseUrl.trimEnd('/')
        listOf(
            // Status reports the selected viewer's recommendation snapshot.
            "$base/v1/status",
            "$base/v1/catalog",
            "$base/v1/media/1",
            "$base/v1/me/home",
            "$base/v1/me/recommendations?limit=10",
            "$base/v1/me/progress/abc",
            "$base/v1/me/search/history",
        ).forEach { assertTrue(it, config.isViewerScopedCatalogTarget(it)) }
        listOf(
            // The household list and its management routes are account-wide.
            "$base/v1/me/profiles",
            "$base/v1/me/profiles/k1",
            // Never to another host, scheme or provider stream endpoint.
            "https://attacker.example.test/v1/status",
            base.replaceFirst("https://", "http://") + "/v1/status",
            "https://upstream.example.test/live/user/pass/1.ts",
        ).forEach { assertFalse(it, config.isViewerScopedCatalogTarget(it)) }
    }
}
