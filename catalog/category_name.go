package main

import "strings"

// populateCategoryNameParts exposes the provider's category naming convention
// without assigning meaning to it. Name remains the exact upstream value.
func populateCategoryNameParts(category *Category) {
	if category == nil {
		return
	}
	category.Prefix, category.Description = splitCategoryName(category.Name)
	category.DisplayName = displayCategoryName(category.Name)
}

func splitCategoryName(raw string) (string, string) {
	name := strings.TrimSpace(raw)
	prefix, description, found := strings.Cut(name, "|")
	if !found {
		return "", name
	}
	prefix = strings.TrimSpace(prefix)
	description = strings.TrimSpace(description)
	if prefix == "" || description == "" {
		return "", name
	}
	return prefix, description
}

// Keep two provider sections distinguishable when their only difference was a
// technical suffix. The lookup key includes the content type for mixed lists.
func distinguishCategoryNames(categories []Category) {
	counts := make(map[[2]string]int, len(categories))
	for _, c := range categories {
		counts[[2]string{c.Type, c.DisplayName}]++
	}
	for i := range categories {
		c := &categories[i]
		if counts[[2]string{c.Type, c.DisplayName}] < 2 {
			continue
		}
		_, tags := splitDisplayTechnical(displayFold(c.Description), false)
		if len(tags) > 0 {
			c.DisplayName += " (" + strings.Join(tags, "/") + ")"
		}
	}
}
