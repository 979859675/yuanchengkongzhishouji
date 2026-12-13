package main

import (
	"embed"
	"encoding/json"
	"fmt"
	"io/fs"
	"math"
	"net/http"
	"path"
	"sort"
	"strconv"
	"strings"
)

//go:embed i18n/*.json
var i18nFS embed.FS

// Bounds on untrusted Accept-Language headers (public unauthenticated routes).
const (
	maxAcceptLanguageBytes   = 1024
	maxAcceptLanguageEntries = 32
	maxLangTagLen            = 35
)

// catalog holds localized user-facing strings for browser OAuth pages.
// Missing keys fall back to the English catalog so partial translations
// still render every label and error message cleanly.
type catalog struct {
	Lang    string
	strings map[string]string
}

var (
	catalogs       map[string]*catalog
	defaultCatalog *catalog
)

func init() {
	catalogs = make(map[string]*catalog)
	entries, err := fs.ReadDir(i18nFS, "i18n")
	if err != nil {
		panic("i18n: read dir: " + err.Error())
	}
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		raw, err := fs.ReadFile(i18nFS, path.Join("i18n", e.Name()))
		if err != nil {
			panic("i18n: read " + e.Name() + ": " + err.Error())
		}
		var m map[string]string
		if err := json.Unmarshal(raw, &m); err != nil {
			panic("i18n: parse " + e.Name() + ": " + err.Error())
		}
		lang := strings.ToLower(strings.TrimSuffix(e.Name(), ".json"))
		catalogs[lang] = &catalog{Lang: lang, strings: m}
	}
	defaultCatalog = catalogs["en"]
	if defaultCatalog == nil {
		panic("i18n: missing embedded i18n/en.json")
	}
}

// T returns the localized string for key, falling back to English if absent.
func (c *catalog) T(key string) string {
	if c != nil {
		if v, ok := c.strings[key]; ok && v != "" {
			return v
		}
	}
	return defaultCatalog.strings[key]
}

// Tf formats the localized string for key with fmt.Sprintf.
func (c *catalog) Tf(key string, args ...any) string {
	return fmt.Sprintf(c.T(key), args...)
}

// catalogForRequest selects the best matching language from Accept-Language,
// defaulting to English.
func catalogForRequest(r *http.Request) *catalog {
	if r == nil {
		return defaultCatalog
	}
	return pickCatalog(r.Header.Get("Accept-Language"))
}

type langPref struct {
	tag   string
	q     float64
	order int
}

// pickCatalog parses an HTTP Accept-Language header (RFC 9110) and returns the
// highest-priority matching embedded catalog, or English if none matches.
func pickCatalog(header string) *catalog {
	return pickCatalogFrom(header, catalogs, defaultCatalog)
}

func pickCatalogFrom(header string, available map[string]*catalog, fallback *catalog) *catalog {
	header = strings.TrimSpace(header)
	if header == "" {
		return fallback
	}
	if len(header) > maxAcceptLanguageBytes {
		header = header[:maxAcceptLanguageBytes]
	}

	prefs := make([]langPref, 0, 8)
	order := 0
	for rest := header; rest != "" && order < maxAcceptLanguageEntries; {
		var part string
		if idx := strings.IndexByte(rest, ','); idx >= 0 {
			part = rest[:idx]
			rest = rest[idx+1:]
		} else {
			part = rest
			rest = ""
		}
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		tag := part
		q := 1.0
		valid := true
		if semi := strings.IndexByte(part, ';'); semi >= 0 {
			tag = strings.TrimSpace(part[:semi])
			for _, param := range strings.Split(part[semi+1:], ";") {
				param = strings.TrimSpace(param)
				if len(param) >= 2 && (param[0] == 'q' || param[0] == 'Q') && param[1] == '=' {
					v, ok := parseQValue(strings.TrimSpace(param[2:]))
					if !ok {
						valid = false
						break
					}
					q = v
				}
			}
		}
		if !valid || tag == "" || len(tag) > maxLangTagLen || q <= 0 {
			continue
		}
		prefs = append(prefs, langPref{
			tag:   strings.ToLower(strings.ReplaceAll(tag, "_", "-")),
			q:     q,
			order: order,
		})
		order++
	}
	sort.Slice(prefs, func(i, j int) bool {
		if prefs[i].q != prefs[j].q {
			return prefs[i].q > prefs[j].q
		}
		return prefs[i].order < prefs[j].order
	})
	for _, p := range prefs {
		if p.tag == "*" {
			return fallback
		}
		if cat := matchTagFrom(p.tag, available); cat != nil {
			return cat
		}
	}
	return fallback
}

// parseQValue parses an RFC 9110 qvalue: 0..1 with digits and optional decimal.
func parseQValue(raw string) (float64, bool) {
	if raw == "" || len(raw) > 5 {
		return 0, false
	}
	for i := 0; i < len(raw); i++ {
		c := raw[i]
		if (c < '0' || c > '9') && c != '.' {
			return 0, false
		}
	}
	v, err := strconv.ParseFloat(raw, 64)
	if err != nil || math.IsNaN(v) || math.IsInf(v, 0) || v < 0 || v > 1 {
		return 0, false
	}
	return v, true
}

func matchTagFrom(tag string, available map[string]*catalog) *catalog {
	if cat, ok := available[tag]; ok {
		return cat
	}
	// Map BCP 47 Chinese script/region subtags to common region-coded filenames
	// (e.g. zh-hans-cn -> zh-cn, zh-hant-tw -> zh-tw).
	if strings.HasPrefix(tag, "zh-") {
		rest := tag[3:]
		sub1 := rest
		sub2 := ""
		if dash := strings.IndexByte(rest, '-'); dash >= 0 {
			sub1 = rest[:dash]
			tail := rest[dash+1:]
			if dash2 := strings.IndexByte(tail, '-'); dash2 >= 0 {
				sub2 = tail[:dash2]
			} else {
				sub2 = tail
			}
		}
		switch sub1 {
		case "hans":
			if cat, ok := available["zh-cn"]; ok {
				return cat
			}
		case "hant":
			if cat, ok := available["zh-tw"]; ok {
				return cat
			}
		}
		if sub2 != "" {
			if cat, ok := available["zh-"+sub2]; ok {
				return cat
			}
		}
	}
	// Fall back progressively by trimming the last subtag (O(len(tag)), no Join allocs).
	for cur := tag; ; {
		dash := strings.LastIndexByte(cur, '-')
		if dash <= 0 {
			return nil
		}
		cur = cur[:dash]
		if cat, ok := available[cur]; ok {
			return cat
		}
	}
}
