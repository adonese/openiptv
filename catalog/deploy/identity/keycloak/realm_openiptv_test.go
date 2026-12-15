package keycloak_test

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"
)

const (
	accountAudience = "openiptv-account-api"
	catalogAudience = "openiptv-catalog-api"
)

type realmRepresentation struct {
	RegistrationAllowed *bool                              `json:"registrationAllowed"`
	AuthenticationFlows []authenticationFlowRepresentation `json:"authenticationFlows"`
	ClientScopes        []clientScopeRepresentation        `json:"clientScopes"`
	Clients             []clientRepresentation             `json:"clients"`
}

type authenticationFlowRepresentation struct {
	Alias                    string                                  `json:"alias"`
	Description              string                                  `json:"description"`
	ProviderID               string                                  `json:"providerId"`
	TopLevel                 bool                                    `json:"topLevel"`
	BuiltIn                  bool                                    `json:"builtIn"`
	AuthenticationExecutions []authenticationExecutionRepresentation `json:"authenticationExecutions"`
}

type authenticationExecutionRepresentation struct {
	Authenticator     string `json:"authenticator"`
	AuthenticatorFlow bool   `json:"authenticatorFlow"`
	Requirement       string `json:"requirement"`
	Priority          int    `json:"priority"`
	UserSetupAllowed  bool   `json:"userSetupAllowed"`
}

type clientScopeRepresentation struct {
	Name string `json:"name"`
}

type clientRepresentation struct {
	ClientID                  string                         `json:"clientId"`
	Enabled                   bool                           `json:"enabled"`
	BearerOnly                bool                           `json:"bearerOnly"`
	PublicClient              bool                           `json:"publicClient"`
	Secret                    string                         `json:"secret"`
	ClientAuthenticatorType   string                         `json:"clientAuthenticatorType"`
	StandardFlowEnabled       bool                           `json:"standardFlowEnabled"`
	ImplicitFlowEnabled       bool                           `json:"implicitFlowEnabled"`
	DirectAccessGrantsEnabled bool                           `json:"directAccessGrantsEnabled"`
	ServiceAccountsEnabled    bool                           `json:"serviceAccountsEnabled"`
	FullScopeAllowed          *bool                          `json:"fullScopeAllowed"`
	RedirectURIs              []string                       `json:"redirectUris"`
	WebOrigins                []string                       `json:"webOrigins"`
	Protocol                  string                         `json:"protocol"`
	Attributes                map[string]string              `json:"attributes"`
	DefaultClientScopes       []string                       `json:"defaultClientScopes"`
	OptionalClientScopes      []string                       `json:"optionalClientScopes"`
	ProtocolMappers           []protocolMapperRepresentation `json:"protocolMappers"`
}

type protocolMapperRepresentation struct {
	Name            string            `json:"name"`
	Protocol        string            `json:"protocol"`
	ProtocolMapper  string            `json:"protocolMapper"`
	ConsentRequired bool              `json:"consentRequired"`
	Config          map[string]string `json:"config"`
}

func loadRealm(t *testing.T) realmRepresentation {
	t.Helper()

	raw, err := os.ReadFile("realm-openiptv.json")
	if err != nil {
		t.Fatalf("read realm: %v", err)
	}

	var realm realmRepresentation
	if err := json.Unmarshal(raw, &realm); err != nil {
		t.Fatalf("parse realm JSON: %v", err)
	}
	return realm
}

func clientsByID(t *testing.T, realm realmRepresentation) map[string]clientRepresentation {
	t.Helper()

	clients := make(map[string]clientRepresentation, len(realm.Clients))
	for _, client := range realm.Clients {
		if _, exists := clients[client.ClientID]; exists {
			t.Fatalf("duplicate clientId %q", client.ClientID)
		}
		clients[client.ClientID] = client
	}
	return clients
}

func TestRealmDisablesPublicSelfRegistration(t *testing.T) {
	realm := loadRealm(t)
	if realm.RegistrationAllowed == nil {
		t.Fatal("registrationAllowed must be explicit")
	}
	if *realm.RegistrationAllowed {
		t.Fatal("public self-registration must remain disabled while the global catalog is private")
	}
}

func TestRealmBrokerFlowAllowsOnlyPreProvisionedUsers(t *testing.T) {
	realm := loadRealm(t)
	const alias = "openiptv approved broker login"

	var matches []authenticationFlowRepresentation
	for _, flow := range realm.AuthenticationFlows {
		if flow.Alias == alias {
			matches = append(matches, flow)
		}
	}
	if len(matches) != 1 {
		t.Fatalf("authentication flow %q count = %d, want 1", alias, len(matches))
	}

	flow := matches[0]
	if flow.Description != "Only existing, administratively provisioned realm users may complete first broker login." {
		t.Fatalf("authentication flow description = %q", flow.Description)
	}
	if flow.ProviderID != "basic-flow" || !flow.TopLevel || flow.BuiltIn {
		t.Fatalf("authentication flow must be a mutable top-level basic flow: %+v", flow)
	}
	want := []authenticationExecutionRepresentation{
		{
			Authenticator:     "idp-detect-existing-broker-user",
			AuthenticatorFlow: false,
			Requirement:       "REQUIRED",
			Priority:          0,
			UserSetupAllowed:  false,
		},
		{
			Authenticator:     "idp-auto-link",
			AuthenticatorFlow: false,
			Requirement:       "REQUIRED",
			Priority:          1,
			UserSetupAllowed:  false,
		},
	}
	if !reflect.DeepEqual(flow.AuthenticationExecutions, want) {
		t.Fatalf("authentication flow executions = %+v, want exactly %+v", flow.AuthenticationExecutions, want)
	}
}

func TestRealmUsesBuiltInBasicDefaultScope(t *testing.T) {
	realm := loadRealm(t)
	for _, scope := range realm.ClientScopes {
		if scope.Name == "basic" {
			t.Fatal("realm must use Keycloak's built-in basic scope, not define a custom scope with the same name")
		}
	}

	clients := clientsByID(t, realm)
	for _, clientID := range []string{"openiptv-tv", "openiptv-mobile", "openiptv-account-web", "openiptv-web"} {
		client, ok := clients[clientID]
		if !ok {
			t.Errorf("required client %q is missing", clientID)
			continue
		}
		assertScopeExactlyOnce(t, clientID, client.DefaultClientScopes, "basic")
	}
}

func TestRealmApplicationClientsEmitAccountAndCatalogAudiences(t *testing.T) {
	clients := clientsByID(t, loadRealm(t))

	for _, audience := range []string{accountAudience, catalogAudience} {
		client, ok := clients[audience]
		if !ok {
			t.Errorf("audience resource client %q is missing", audience)
			continue
		}
		if !client.Enabled || !client.BearerOnly || client.Protocol != "openid-connect" {
			t.Errorf("audience resource client %q must be an enabled bearer-only OIDC client", audience)
		}
	}

	wantMappers := map[string]string{
		"account-api-audience": accountAudience,
		"catalog-api-audience": catalogAudience,
	}
	for _, clientID := range []string{"openiptv-tv", "openiptv-mobile", "openiptv-web"} {
		client, ok := clients[clientID]
		if !ok {
			t.Errorf("required client %q is missing", clientID)
			continue
		}
		for mapperName, audience := range wantMappers {
			assertAudienceMapper(t, clientID, client.ProtocolMappers, mapperName, audience)
		}
	}
}

func TestRealmWebClientIsConfidentialCodePKCEAndLeastPrivilege(t *testing.T) {
	client, ok := clientsByID(t, loadRealm(t))["openiptv-web"]
	if !ok {
		t.Fatal("required client openiptv-web is missing")
	}
	if !client.Enabled || client.BearerOnly || client.PublicClient || client.Protocol != "openid-connect" {
		t.Fatalf("openiptv-web must be an enabled confidential OIDC client: %+v", client)
	}
	if client.Secret != "${OPENIPTV_WEB_CLIENT_SECRET}" {
		t.Fatalf("openiptv-web secret must be the runtime placeholder, got %q", client.Secret)
	}
	if client.ClientAuthenticatorType != "client-secret" {
		t.Fatalf("openiptv-web authenticator = %q, want client-secret", client.ClientAuthenticatorType)
	}
	if !client.StandardFlowEnabled || client.ImplicitFlowEnabled || client.DirectAccessGrantsEnabled || client.ServiceAccountsEnabled {
		t.Fatal("openiptv-web must allow authorization code without implicit, password or service-account grants")
	}
	if client.FullScopeAllowed == nil || *client.FullScopeAllowed {
		t.Fatal("openiptv-web must explicitly disable full-scope role access")
	}
	if got, want := client.RedirectURIs, []string{"${OPENIPTV_WEB_PUBLIC_URL}/auth/callback"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("openiptv-web redirect URIs = %q, want %q", got, want)
	}
	if len(client.WebOrigins) != 0 {
		t.Fatalf("server-side openiptv-web must not grant browser CORS origins: %q", client.WebOrigins)
	}
	if got := client.Attributes["pkce.code.challenge.method"]; got != "S256" {
		t.Fatalf("openiptv-web PKCE method = %q, want S256", got)
	}
	if client.Attributes["oauth2.device.authorization.grant.enabled"] != "true" {
		t.Fatal("web client must support phone approval for Samsung and web")
	}
	if got, want := client.DefaultClientScopes, []string{"basic"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("openiptv-web default scopes = %q, want least-privilege %q", got, want)
	}
	if got, want := client.OptionalClientScopes, []string{"profile", "email", "offline_access"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("openiptv-web optional scopes = %q, want %q", got, want)
	}
	if len(client.ProtocolMappers) != 2 {
		t.Fatalf("openiptv-web protocol mapper count = %d, want only the two API audiences", len(client.ProtocolMappers))
	}
}

func assertScopeExactlyOnce(t *testing.T, clientID string, scopes []string, want string) {
	t.Helper()

	count := 0
	for _, scope := range scopes {
		if scope == want {
			count++
		}
	}
	if count != 1 {
		t.Errorf("client %q default scope %q count = %d, want 1", clientID, want, count)
	}
}

func assertAudienceMapper(
	t *testing.T,
	clientID string,
	mappers []protocolMapperRepresentation,
	mapperName string,
	audience string,
) {
	t.Helper()

	matches := make([]protocolMapperRepresentation, 0, 1)
	for _, mapper := range mappers {
		if mapper.Name == mapperName {
			matches = append(matches, mapper)
		}
	}
	if len(matches) != 1 {
		t.Errorf("client %q mapper %q count = %d, want 1", clientID, mapperName, len(matches))
		return
	}

	mapper := matches[0]
	if mapper.Protocol != "openid-connect" || mapper.ProtocolMapper != "oidc-audience-mapper" {
		t.Errorf("client %q mapper %q is not an OIDC audience mapper", clientID, mapperName)
	}
	if mapper.ConsentRequired {
		t.Errorf("client %q mapper %q unexpectedly requires consent", clientID, mapperName)
	}
	wantConfig := map[string]string{
		"included.client.audience":  audience,
		"id.token.claim":            "false",
		"access.token.claim":        "true",
		"lightweight.claim":         "false",
		"introspection.token.claim": "true",
	}
	for key, want := range wantConfig {
		if got := mapper.Config[key]; got != want {
			t.Errorf("client %q mapper %q config %q = %q, want %q", clientID, mapperName, key, got, want)
		}
	}
}
