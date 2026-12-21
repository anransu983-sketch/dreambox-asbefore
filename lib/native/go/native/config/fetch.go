// Package config provides configuration loading and processing for the native bridge.
package config

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	U "net/url"
	"os"
	P "path"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"cfa/native/app"

	clashHttp "github.com/metacubex/mihomo/component/http"
	mihomoConfig "github.com/metacubex/mihomo/config"
	RB "github.com/metacubex/mihomo/rules/bundle"
)

// Status represents a progress or subscription update event reported during profile fetching.
type Status struct {
	Action            string   `json:"action"`
	Args              []string `json:"args"`
	Progress          int      `json:"progress"`
	MaxProgress       int      `json:"max"`
	SubUpload         *int64   `json:"subUpload,omitempty"`
	SubDownload       *int64   `json:"subDownload,omitempty"`
	SubTotal          *int64   `json:"subTotal,omitempty"`
	SubExpire         *int64   `json:"subExpire,omitempty"`
	SubUpdateInterval *int64   `json:"subUpdateInterval,omitempty"`
	SubTitle          string   `json:"subTitle,omitempty"`
	SubFilename       string   `json:"subFilename,omitempty"`
}

type fetchHeader struct {
	SubscriptionUserInfo  string
	ProfileUpdateInterval string
	ProfileTitle          string
	SubscriptionTitle     string
	ContentDisposition    string
}

var (
	customUserAgent string
	userAgentMutex  sync.RWMutex
	ageSecretKey    string
	ageKeyMutex     sync.RWMutex

	filenameStarPattern = regexp.MustCompile(`(?i)filename\*=([^']*)'([^']*)'([^;]+)`)
	filenamePattern     = regexp.MustCompile(`(?i)filename=([^;]+)`)
)

// SetCustomUserAgent overrides the User-Agent header used for profile downloads.
func SetCustomUserAgent(ua string) {
	userAgentMutex.Lock()
	defer userAgentMutex.Unlock()
	customUserAgent = ua
}

// SetAgeSecretKey stores the age secret key used for profile decryption.
func SetAgeSecretKey(key string) {
	ageKeyMutex.Lock()
	defer ageKeyMutex.Unlock()
	ageSecretKey = key
}

// GetAgeSecretKey returns the currently configured age secret key.
func GetAgeSecretKey() string {
	ageKeyMutex.RLock()
	defer ageKeyMutex.RUnlock()
	return ageSecretKey
}

// GetCustomUserAgent returns the currently configured User-Agent string.
func GetCustomUserAgent() string {
	userAgentMutex.RLock()
	defer userAgentMutex.RUnlock()
	if customUserAgent != "" {
		return customUserAgent
	}
	return "ClashMetaForAndroid/" + app.VersionName()
}

func openURL(ctx context.Context, url string) (io.ReadCloser, fetchHeader, error) {
	response, err := clashHttp.HttpRequest(ctx, url, http.MethodGet, http.Header{"User-Agent": {GetCustomUserAgent()}}, nil)

	if err != nil {
		return nil, fetchHeader{}, err
	}

	// Audit 04 A-10/A-11: an HTTP error page must never be saved as a
	// config/provider file. Whether mihomo's HttpRequest rejects non-2xx
	// internally is not visible from this repo, so check explicitly.
	if response.StatusCode < 200 || response.StatusCode > 299 {
		_ = response.Body.Close()
		return nil, fetchHeader{}, fmt.Errorf("http status %d fetching %s", response.StatusCode, url)
	}

	return response.Body, fetchHeader{
		SubscriptionUserInfo:  response.Header.Get("subscription-userinfo"),
		ProfileUpdateInterval: response.Header.Get("profile-update-interval"),
		ProfileTitle:          response.Header.Get("profile-title"),
		SubscriptionTitle:     response.Header.Get("subscription-title"),
		ContentDisposition:    response.Header.Get("content-disposition"),
	}, nil
}

func openContent(url string) (io.ReadCloser, error) {
	return app.OpenContent(url)
}

func fetch(url *U.URL, file string) (fetchHeader, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	var reader io.ReadCloser
	var header fetchHeader
	var err error

	switch url.Scheme {
	case "http", "https":
		reader, header, err = openURL(ctx, url.String())
	case "content":
		reader, err = openContent(url.String())
	default:
		err = fmt.Errorf("unsupported scheme %s of %s", url.Scheme, url)
	}

	if err != nil {
		return fetchHeader{}, err
	}

	defer reader.Close()

	return header, writeFile(file, reader)
}

func writeFile(file string, reader io.Reader) error {
	_ = os.MkdirAll(P.Dir(file), 0700)

	f, err := os.OpenFile(file, os.O_WRONLY|os.O_TRUNC|os.O_CREATE, 0600)
	if err != nil {
		return err
	}

	defer f.Close()

	_, err = io.Copy(f, reader)
	if err != nil {
		_ = os.Remove(file)
	}

	return err
}

// parseSubscriptionValue strict-parses one subscription-userinfo field
// (audit 04 A-08). The old parser took a digit prefix, so "1e9" became 1,
// "abc"/empty/overflow became 0 and "-123" stayed negative — and because it
// always returned a value, those malformed results overwrote stored good
// data. Now anything that is not a clean non-negative number reports
// ok=false and the caller leaves the field unset, so Kotlin keeps the
// previously stored value. Plain integers parse exactly; float/scientific
// forms some panels emit ("1.5e12") are accepted via ParseFloat.
func parseSubscriptionValue(value string) (int64, bool) {
	value = strings.Trim(strings.TrimSpace(value), `"'`)
	if value == "" {
		return 0, false
	}
	if parsed, err := strconv.ParseInt(value, 10, 64); err == nil {
		if parsed < 0 {
			return 0, false
		}
		return parsed, true
	}
	parsedFloat, err := strconv.ParseFloat(value, 64)
	// NaN passes both range comparisons, so reject non-finite explicitly.
	if err != nil || math.IsNaN(parsedFloat) || math.IsInf(parsedFloat, 0) || parsedFloat < 0 || parsedFloat > 9.0e18 {
		return 0, false
	}
	return int64(parsedFloat + 0.5), true
}

// parseSubscriptionExpire converts an expire field to epoch millis
// (audit 04 A-09). The standard unit is seconds; a millisecond-magnitude
// value from a non-standard panel is taken as millis instead of being
// multiplied by 1000 again (which produced expiries tens of thousands of
// years out). Absurd magnitudes and zero report ok=false so the stored
// expiry survives.
func parseSubscriptionExpire(value string) (int64, bool) {
	parsed, ok := parseSubscriptionValue(value)
	if !ok || parsed == 0 {
		return 0, false
	}
	// 2100-01-01 in seconds / millis respectively.
	const maxExpireSeconds = 4_102_444_800
	const maxExpireMillis = 4_102_444_800_000
	switch {
	case parsed <= maxExpireSeconds:
		return parsed * 1000, true
	case parsed >= 100_000_000_000 && parsed <= maxExpireMillis:
		return parsed, true
	default:
		return 0, false
	}
}

// parseProfileUpdateInterval converts the profile-update-interval header
// (whole hours) to SECONDS. The Kotlin side stores and consumes
// Imported.interval strictly as seconds (MIN_INTERVAL_SECONDS,
// PeriodicWorkRequest in TimeUnit.SECONDS, anchor + interval*1000 ms), so
// returning milliseconds here inflated the auto-update period 1000x.
// A missing, unparsable, or non-positive header reports ok=false so the
// caller keeps the previously stored interval instead of clearing a
// user-configured one.
func parseProfileUpdateInterval(value string) (int64, bool) {
	hours, err := strconv.ParseInt(strings.TrimSpace(value), 10, 64)
	if err != nil {
		return 0, false
	}
	if hours <= 0 {
		return 0, false
	}
	// Cap before multiplying: time.Duration is int64 nanoseconds and would
	// overflow (wrapping negative) for absurd header values. One year is far
	// beyond any real subscription interval.
	const maxHours = 24 * 365
	if hours > maxHours {
		hours = maxHours
	}
	interval := time.Duration(hours) * time.Hour
	// Align with the Kotlin MIN_INTERVAL_SECONDS gate (30 minutes). Whole
	// hours are already >= 1h, so this only documents the floor.
	if interval < 30*time.Minute {
		interval = 30 * time.Minute
	}
	return int64(interval / time.Second), true
}

func decodeTitleBase64(encoded string) string {
	encoded = strings.Trim(strings.TrimSpace(encoded), `"'`)
	if encoded == "" {
		return ""
	}
	bytes, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(bytes))
}

func decodeTitleFallback(value string) string {
	if decoded, err := U.QueryUnescape(value); err == nil && strings.TrimSpace(decoded) != "" {
		return strings.TrimSpace(decoded)
	}
	if decoded := decodeTitleBase64(value); decoded != "" {
		return decoded
	}
	return value
}

func decodeSubscriptionTitle(value string) string {
	value = strings.Trim(strings.TrimSpace(value), `"'`)
	if value == "" {
		return ""
	}

	if strings.HasPrefix(strings.ToLower(value), "base64:") {
		if decoded := decodeTitleBase64(value[len("base64:"):]); decoded != "" {
			return decoded
		}
		return value
	}

	if parts := strings.SplitN(value, "'", 3); len(parts) == 3 {
		if decoded, err := U.QueryUnescape(parts[2]); err == nil && strings.TrimSpace(decoded) != "" {
			return strings.TrimSpace(decoded)
		}
	}

	return decodeTitleFallback(value)
}

func parseFilenameFromContentDisposition(value string) string {
	value = strings.TrimSpace(value)
	if value == "" {
		return ""
	}
	if match := filenameStarPattern.FindStringSubmatch(value); len(match) == 4 {
		filename := strings.Trim(match[3], ` "'`)
		if decoded, err := U.QueryUnescape(filename); err == nil && strings.TrimSpace(decoded) != "" {
			return strings.TrimSpace(decoded)
		}
		return filename
	}
	if match := filenamePattern.FindStringSubmatch(value); len(match) == 2 {
		return strings.Trim(match[1], ` "'`)
	}
	return ""
}

func (h fetchHeader) isEmpty() bool {
	return h.SubscriptionUserInfo == "" && h.ProfileUpdateInterval == "" && h.ProfileTitle == "" && h.SubscriptionTitle == "" && h.ContentDisposition == ""
}

func applySubscriptionUserInfo(status *Status, userInfo string) {
	for _, flag := range strings.Split(userInfo, ";") {
		parts := strings.SplitN(flag, "=", 2)
		if len(parts) != 2 {
			continue
		}
		key := strings.ToLower(strings.TrimSpace(parts[0]))
		value := strings.TrimSpace(parts[1])
		// Exact key match (audit 04 A-08): substring matching let unrelated
		// keys containing e.g. "total" clobber the real field. Malformed
		// values leave the field unset so stored data is kept.
		switch key {
		case "upload":
			if v, ok := parseSubscriptionValue(value); ok {
				status.SubUpload = &v
			}
		case "download":
			if v, ok := parseSubscriptionValue(value); ok {
				status.SubDownload = &v
			}
		case "total":
			if v, ok := parseSubscriptionValue(value); ok {
				status.SubTotal = &v
			}
		case "expire":
			if v, ok := parseSubscriptionExpire(value); ok {
				status.SubExpire = &v
			}
		}
	}
}

func reportSubscriptionInfo(header fetchHeader, reportStatus func(string)) {
	if header.isEmpty() {
		return
	}

	status := Status{
		Action:      "SubscriptionInfo",
		Args:        []string{},
		Progress:    -1,
		MaxProgress: -1,
	}

	if header.SubscriptionUserInfo != "" {
		applySubscriptionUserInfo(&status, header.SubscriptionUserInfo)
	}

	if interval, ok := parseProfileUpdateInterval(header.ProfileUpdateInterval); ok {
		status.SubUpdateInterval = &interval
	}
	status.SubTitle = decodeSubscriptionTitle(firstNonEmpty(header.ProfileTitle, header.SubscriptionTitle))
	status.SubFilename = parseFilenameFromContentDisposition(header.ContentDisposition)

	bytes, _ := json.Marshal(&status)
	reportStatus(string(bytes))
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if strings.TrimSpace(value) != "" {
			return value
		}
	}
	return ""
}

// FetchAndValid downloads a profile from the given URL, validates it, and saves it to disk.
func FetchAndValid(
	path string,
	url string,
	force bool,
	reportStatus func(string),
) error {
	configPath := P.Join(path, "config.yaml")

	if _, err := os.Stat(configPath); os.IsNotExist(err) || force {
		url, err := U.Parse(url)
		if err != nil {
			return err
		}

		bytes, _ := json.Marshal(&Status{
			Action:      "FetchConfiguration",
			Args:        []string{url.Host},
			Progress:    -1,
			MaxProgress: -1,
		})

		reportStatus(string(bytes))

		header, err := fetch(url, configPath)
		if err != nil {
			return err
		}
		reportSubscriptionInfo(header, reportStatus)
	}

	rawCfg, err := UnmarshalAndPatch(path)
	if err != nil {
		return err
	}

	// Audit 04 A-11: provider files used to be fetched only when missing,
	// so a fixed-path provider kept serving stale nodes (or a saved HTTP
	// error page) across every subscription update. On a forced update
	// (force=true, i.e. a real subscription refresh) providers are
	// re-fetched into a temp sibling and swapped in only on success: a
	// failed refresh keeps the previous good file, and a failed first
	// fetch (no previous file) fails the update instead of committing a
	// profile whose providers can never load. Local validation
	// (force=false) still skips existing files.
	var providerErr error
	forEachProviders(rawCfg, func(index int, total int, name string, provider map[string]any, prefix string) {
		bytes, _ := json.Marshal(&Status{
			Action:      "FetchProviders",
			Args:        []string{name},
			Progress:    index,
			MaxProgress: total,
		})

		reportStatus(string(bytes))

		u, uok := provider["url"]
		p, pok := provider["path"]

		if !uok || !pok {
			return
		}

		us, uok := u.(string)
		ps, pok := p.(string)

		if !uok || !pok {
			return
		}

		_, statErr := os.Stat(ps)
		exists := statErr == nil
		if exists && !force {
			return
		}

		url, err := U.Parse(us)
		if err != nil {
			if !exists && providerErr == nil {
				providerErr = fmt.Errorf("provider %s: invalid url: %w", name, err)
			}
			return
		}

		tempPath := ps + ".fetching"
		_ = os.Remove(tempPath)
		fetched := false
		if prefix == RULES {
			if pathInBundle, ok := provider["path-in-bundle"].(string); ok && pathInBundle != "" {
				if file, err := RB.Open(pathInBundle); err == nil {
					writeErr := writeFile(tempPath, file)
					_ = file.Close()
					fetched = writeErr == nil
				}
			}
		}
		if !fetched {
			if _, err := fetch(url, tempPath); err != nil {
				_ = os.Remove(tempPath)
				if !exists && providerErr == nil {
					providerErr = fmt.Errorf("provider %s: %w", name, err)
				}
				return
			}
		}
		if info, err := os.Stat(tempPath); err != nil || info.Size() == 0 {
			_ = os.Remove(tempPath)
			if !exists && providerErr == nil {
				providerErr = fmt.Errorf("provider %s: empty response", name)
			}
			return
		}
		if err := os.Rename(tempPath, ps); err != nil {
			// Rename over an existing file can fail on some filesystems;
			// fall back to remove+rename. The staging directory is a copy,
			// so the committed profile is untouched either way.
			_ = os.Remove(ps)
			if err := os.Rename(tempPath, ps); err != nil {
				_ = os.Remove(tempPath)
				if providerErr == nil {
					providerErr = fmt.Errorf("provider %s: %w", name, err)
				}
			}
		}
	})
	if providerErr != nil {
		return providerErr
	}

	bytes, _ := json.Marshal(&Status{
		Action:      "Verifying",
		Args:        []string{},
		Progress:    0xffff,
		MaxProgress: 0xffff,
	})

	reportStatus(string(bytes))

	// Audit 04 A-10: UnmarshalAndPatch only proves the YAML parses and has
	// proxies/providers. Run mihomo's full semantic parse (node fields,
	// group/rule references) so a semantically broken config is rejected
	// here, while the previous good config is still committed, instead of
	// at proxy start after the swap.
	if _, err := mihomoConfig.ParseRawConfig(rawCfg); err != nil {
		return fmt.Errorf("config validation failed: %w", err)
	}

	return nil
}
