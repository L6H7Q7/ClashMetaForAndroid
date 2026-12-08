package config

import (
	"slices"
	"testing"
)

func TestPrependDirectDomains(t *testing.T) {
	original := []string{
		"DOMAIN-SUFFIX,com,Proxy",
		"DOMAIN-SUFFIX, BING.COM ,DIRECT",
		"DOMAIN-SUFFIX,bing.com,DIRECT",
		"DOMAIN-SUFFIX,nvidia.com,Proxy",
		"MATCH,Proxy",
	}
	domains := []string{"bing.com", "nvidia.cn", "bing.com"}
	want := []string{
		"DOMAIN-SUFFIX,bing.com,DIRECT",
		"DOMAIN-SUFFIX,nvidia.cn,DIRECT",
		"DOMAIN-SUFFIX,com,Proxy",
		"DOMAIN-SUFFIX,nvidia.com,Proxy",
		"MATCH,Proxy",
	}

	got := prependDirectDomains(original, domains)
	if !slices.Equal(got, want) {
		t.Fatalf("rules = %v, want %v", got, want)
	}
	if repeated := prependDirectDomains(got, domains); !slices.Equal(repeated, want) {
		t.Fatalf("after a second load: rules = %v, want %v", repeated, want)
	}
	if empty := prependDirectDomains(original, []string{}); !slices.Equal(empty, original) {
		t.Fatalf("empty preferences should preserve the profile's rules, got %v", empty)
	}
}
