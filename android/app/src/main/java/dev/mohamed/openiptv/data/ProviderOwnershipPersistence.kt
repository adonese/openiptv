package dev.mohamed.openiptv.data

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace

/** A queued operation carries its owner's namespace even after the foreground account changes. */
internal fun IptvDatabase.requireCapturedPersonalizationProvider(scope: PersonalizationScope) {
    check(!scope.profileId.startsWith("acct-") || scope.profileId.isAccountPersonalizationNamespace()) {
        "Captured account namespace is invalid"
    }
    val owner = if (scope.profileId.isAccountPersonalizationNamespace()) {
        // A household viewer's captured work belongs to the account that owns its providers.
        providerOwnerNamespaceFor(scope.profileId)
    } else {
        // Named local profiles belong to the explicit guest provider, not a signed-in account.
        LEGACY_PERSONALIZATION_NAMESPACE
    }
    check(providerForOwner(scope.providerId, owner) != null) {
        "Provider is unavailable for the captured account"
    }
}

internal fun SQLiteDatabase.requireCapturedPersonalizationProvider(scope: PersonalizationScope) {
    check(rawQuery(
        "SELECT 1 FROM providers WHERE id=? AND (owner_namespace=? OR " +
            "(owner_namespace='$LEGACY_PERSONALIZATION_NAMESPACE' AND ? NOT LIKE 'acct-%'))",
        arrayOf(scope.providerId.toString(), providerOwnerNamespaceOf(scope.profileId), scope.profileId),
    ).use(Cursor::moveToFirst)) { "Provider is unavailable for the captured account" }
}

internal fun IptvDatabase.requireActivePersonalizationProvider(scope: PersonalizationScope) {
    requireOwnedProvider(scope.providerId)
    requireCapturedPersonalizationProvider(scope)
}

/** Columns are internal SQL identifiers. This never substitutes the foreground account. */
internal fun personalizationProviderOwnerPredicate(providerColumn: String, namespaceColumn: String): String =
    "EXISTS (SELECT 1 FROM providers AS scoped_provider WHERE scoped_provider.id=$providerColumn AND " +
        "(scoped_provider.owner_namespace=${viewerOwnerSql(namespaceColumn)} OR " +
        "(scoped_provider.owner_namespace='$LEGACY_PERSONALIZATION_NAMESPACE' AND $namespaceColumn NOT LIKE 'acct-%')))"

/** The active materialized personalization namespace (a viewer namespace while signed in). */
internal const val ACTIVE_VIEWER_NAMESPACE_SQL =
    "(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)"

/**
 * SQL naming the account-wide provider owner of [namespaceExpr]. The expression is evaluated
 * twice, so it must be a column or a subquery, never a positional `?` placeholder.
 */
internal fun viewerOwnerSql(namespaceExpr: String): String {
    require('?' !in namespaceExpr) { "Viewer owner SQL needs a column or subquery" }
    return "COALESCE((SELECT viewer_owner.owner_namespace FROM personalization_viewer_owners AS viewer_owner " +
        "WHERE viewer_owner.viewer_namespace=$namespaceExpr),$namespaceExpr)"
}

/** The provider owner of a personalization namespace; unmapped namespaces own themselves. */
internal fun SQLiteDatabase.providerOwnerNamespaceOf(namespace: String): String = rawQuery(
    "SELECT owner_namespace FROM personalization_viewer_owners WHERE viewer_namespace=?",
    arrayOf(namespace),
).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else namespace }
