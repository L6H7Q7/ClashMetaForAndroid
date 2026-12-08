package config

import "strings"

func prependDirectDomains(rules, domains []string) []string {
	if len(domains) == 0 {
		return rules
	}

	result := make([]string, 0, len(rules)+len(domains))
	added := make(map[string]bool, len(domains))
	for _, domain := range domains {
		if domain == "" || strings.ContainsAny(domain, ",\r\n") || added[domain] {
			continue
		}
		added[domain] = true
		result = append(result, "DOMAIN-SUFFIX,"+domain+",DIRECT")
	}

	for _, rule := range rules {
		parts := strings.Split(rule, ",")
		if len(parts) == 3 &&
			strings.TrimSpace(parts[0]) == "DOMAIN-SUFFIX" &&
			added[strings.ToLower(strings.TrimSpace(parts[1]))] &&
			strings.TrimSpace(parts[2]) == "DIRECT" {
			continue
		}
		result = append(result, rule)
	}
	return result
}
