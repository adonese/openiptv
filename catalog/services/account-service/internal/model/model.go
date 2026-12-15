package model

import "time"

type Principal struct {
	Subject         string `json:"subject"`
	Email           string `json:"email,omitempty"`
	Name            string `json:"name,omitempty"`
	AuthorizedParty string `json:"-"`
}

type ProviderSecret struct {
	Endpoint string            `json:"endpoint"`
	Username string            `json:"username,omitempty"`
	Password string            `json:"password,omitempty"`
	Extra    map[string]string `json:"extra,omitempty"`
}

type Provider struct {
	ID          string         `json:"id"`
	DisplayName string         `json:"display_name"`
	Kind        string         `json:"kind"`
	Secret      ProviderSecret `json:"configuration"`
	Revision    int64          `json:"revision"`
	CreatedAt   time.Time      `json:"created_at"`
	UpdatedAt   time.Time      `json:"updated_at"`
}

type ProviderRecord struct {
	ID             string
	Subject        string
	DisplayName    string
	Kind           string
	SecretEnvelope []byte
	Revision       int64
	CreatedAt      time.Time
	UpdatedAt      time.Time
}
