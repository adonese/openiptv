#include <jni.h>

#include <algorithm>
#include <array>
#include <exception>
#include <new>
#include <optional>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace {
using Text = std::u16string;
using View = std::u16string_view;
constexpr jsize kMaxBatchSize = 256;
constexpr jsize kMaxTitleLength = 32768;
constexpr jsize kFieldsPerTitle = 6;

bool space(char16_t c) { return c == u' ' || (c >= u'\t' && c <= u'\r'); }
bool digit(char16_t c) { return c >= u'0' && c <= u'9'; }
bool letter(char16_t c) { return (c >= u'A' && c <= u'Z') || (c >= u'a' && c <= u'z'); }
char16_t upper(char16_t c) { return c >= u'a' && c <= u'z' ? c - (u'a' - u'A') : c; }
View trim(View text) {
    while (!text.empty() && space(text.front())) text.remove_prefix(1);
    while (!text.empty() && space(text.back())) text.remove_suffix(1);
    return text;
}
void trimEnd(Text& text) {
    while (!text.empty() && space(text.back())) text.pop_back();
}

char16_t typography(char16_t c) {
    switch (c) {
        case u'ᴬ': return u'A'; case u'ᴮ': return u'B'; case u'ᶜ': return u'C';
        case u'ᴰ': return u'D'; case u'ᴱ': return u'E'; case u'ᶠ': return u'F';
        case u'ᴳ': return u'G'; case u'ᴴ': return u'H'; case u'ᴵ': return u'I';
        case u'ᴶ': return u'J'; case u'ᴷ': return u'K'; case u'ᴸ': return u'L';
        case u'ᴹ': return u'M'; case u'ᴺ': return u'N'; case u'ᴼ': return u'O';
        case u'ᴾ': return u'P'; case u'ᴿ': return u'R'; case u'ᵀ': return u'T';
        case u'ᵁ': return u'U'; case u'ⱽ': return u'V'; case u'ᵂ': return u'W';
        case u'⁰': return u'0'; case u'¹': return u'1'; case u'²': return u'2';
        case u'³': return u'3'; case u'⁴': return u'4'; case u'⁵': return u'5';
        case u'⁶': return u'6'; case u'⁷': return u'7'; case u'⁸': return u'8';
        case u'⁹': return u'9'; default: return c;
    }
}

// Android/JVM regex Unicode versions and root-locale case expansions need not
// agree with an ASCII scanner. Keep unusual whitespace, numeric syntax and
// ASCII-equivalent non-ASCII case forms on the Kotlin oracle. Ordinary Unicode
// title text, NUL and unpaired UTF-16 surrogates remain losslessly native.
bool needsOracle(char16_t c) {
    if ((c >= 0x1c && c <= 0x1f) || c == 0x85 || c == 0xa0 || c == 0x1680 ||
        c == 0x180e || (c >= 0x2000 && c <= 0x200b) || c == 0x2028 || c == 0x2029 ||
        c == 0x202f || c == 0x205f || c == 0x3000 || c == 0xfeff ||
        c == 0xdf || c == 0x130 || c == 0x131 || c == 0x17f || c == 0x212a ||
        (c >= 0xfb00 && c <= 0xfb06)) return true;
    constexpr char16_t decimalStarts[] = {
        0x0660, 0x06f0, 0x07c0, 0x0966, 0x09e6, 0x0a66, 0x0ae6, 0x0b66,
        0x0be6, 0x0c66, 0x0ce6, 0x0d66, 0x0de6, 0x0e50, 0x0ed0, 0x0f20,
        0x1040, 0x1090, 0x17e0, 0x1810, 0x1946, 0x19d0, 0x1a80, 0x1a90,
        0x1b50, 0x1bb0, 0x1c40, 0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0,
        0xa9f0, 0xaa50, 0xabf0, 0xff10,
    };
    if (c >= 0x660) {
        for (const auto start : decimalStarts) if (c >= start && c <= start + 9) return true;
    }
    return false;
}

Text uppercase(View text, bool removeSpaces = false) {
    Text result;
    result.reserve(text.size());
    for (const auto c : trim(text)) if (!removeSpaces || c != u' ') result.push_back(upper(c));
    return result;
}
bool member(View list, View token) {
    if (token.empty() || token.find(u'|') != View::npos) return false;
    Text needle(u"|");
    needle.append(token);
    needle.push_back(u'|');
    return list.find(needle) != View::npos;
}

struct Tag {
    Text value;
    char16_t kind;
};
std::optional<Tag> parseTag(View raw) {
    auto normalized = uppercase(raw, true);
    constexpr View lists[] = {
        u"|AR|EN|DE|FR|ES|IT|PT|NL|TR|RU|PL|EL|GR|HE|FA|IR|HI|UR|ZH|JA|KO|QC|BG|RO|HU|CS|SK|SV|DA|NO|FI|ID|TH|VI|MS|",
        u"|8K|4K|UHD|FHD|HD|SD|3840P|2160P|1080P|720P|",
        u"|NETFLIX|NF|AMAZON|AMZN|PRIME|D+|DISNEY+|DSNP|HBO|HMAX|MAX|APPLETV+|ATVP|A+|OSN|SHAHID|VIP|AMZ|",
        u"|SUBS|SUB|SUBBED|HARDSUB|HARDSUBS|CC|SDH|S|",
        u"|WEB|WEBDL|WEB-DL|BLURAY|BD|REMUX|TOP|SC|D|DUB|DUBBED|DOC|HEVC|H265|H264|RAW|",
    };
    if (normalized.empty()) return std::nullopt;
    for (size_t i = 0; i < std::size(lists); ++i) {
        if (member(lists[i], normalized)) return Tag{std::move(normalized), static_cast<char16_t>(u'0' + i)};
    }
    return std::nullopt;
}
View stripBrackets(View text) {
    text = trim(text);
    if (text.size() >= 2 && text.front() == u'[' && text.back() == u']') {
        text.remove_prefix(1);
        text.remove_suffix(1);
    }
    return trim(text);
}
bool separator(char16_t c) {
    return space(c) || c == u'-' || c == u'_' || c == u'/' || c == u'|' || c == u'·';
}
std::vector<Tag> parsePrefix(View prefix) {
    prefix = stripBrackets(prefix);
    if (auto tag = parseTag(prefix)) return {std::move(*tag)};
    std::vector<Tag> result;
    size_t start = 0;
    while (start < prefix.size()) {
        while (start < prefix.size() && separator(prefix[start])) ++start;
        size_t end = start;
        while (end < prefix.size() && !separator(prefix[end])) ++end;
        const auto token = stripBrackets(prefix.substr(start, end - start));
        if (!token.empty()) {
            auto parsed = parseTag(token);
            if (!parsed) return {};
            result.push_back(std::move(*parsed));
        }
        start = end;
    }
    return result;
}
std::optional<Text> country(View token, View countries) {
    auto code = uppercase(token);
    if (!code.empty() && member(countries, code)) return code;
    return std::nullopt;
}
void addDistinct(std::vector<Tag>& tags, Tag tag) {
    for (const auto& existing : tags) {
        if (existing.kind == tag.kind && existing.value == tag.value) return;
    }
    tags.push_back(std::move(tag));
}

using Fields = std::array<std::optional<Text>, kFieldsPerTitle>;
Fields parse(View original, View countries) {
    Fields result;
    if (original.size() > kMaxTitleLength) return result;
    Text normalized;
    normalized.reserve(original.size());
    for (const auto c : original) {
        const auto replacement = typography(c);
        if (needsOracle(replacement)) return result;
        normalized.push_back(replacement);
    }
    View trimmed = trim(normalized);
    if (!trimmed.empty() && (trimmed.back() == u'◉' || trimmed.back() == u'●')) {
        trimmed.remove_suffix(1);
        trimmed = trim(trimmed);
    }
    Text raw;
    raw.reserve(trimmed.size());
    bool inSpace = false;
    for (const auto c : trimmed) {
        if (space(c)) {
            if (!inSpace) raw.push_back(u' ');
            inSpace = true;
        } else {
            raw.push_back(c);
            inSpace = false;
        }
    }
    result[4] = Text();
    if (raw.empty()) {
        result[0] = Text(original);
        return result;
    }
    View classified(raw);
    bool vip = false;
    if (classified.size() >= 4 && upper(classified[0]) == u'V' &&
        upper(classified[1]) == u'I' && upper(classified[2]) == u'P' && classified[3] == u':') {
        auto remainder = trim(classified.substr(4));
        if (!remainder.empty()) {
            vip = true;
            classified = remainder;
        }
    }
    const auto delimiter = classified.find(u" - ");
    size_t colonLength = 0;
    for (size_t i = 0; i < classified.size() && i < 5; ++i) {
        if (i >= 2 && i <= 4 && classified[i] == u':' && i + 1 < classified.size() && space(classified[i + 1])) {
            colonLength = i + 2;
            break;
        }
        if (!letter(classified[i]) && !digit(classified[i]) && classified[i] != u'+') break;
    }
    std::optional<Text> prefix;
    if (delimiter != View::npos && delimiter > 0) prefix = Text(trim(classified.substr(0, delimiter)));
    else if (colonLength != 0) prefix = Text(classified.substr(0, colonLength - 2));
    if (prefix) {
        // Locale.ROOT uppercase can expand Unicode into multiple ASCII letters.
        // Middot is a supported separator; all other non-ASCII prefix syntax is
        // delegated to the oracle rather than approximating locale behavior.
        for (const auto c : *prefix) if (c > 127 && c != u'·') return Fields();
    }
    auto prefixTags = prefix ? parsePrefix(*prefix) : std::vector<Tag>();
    auto prefixCountry = prefix ? country(*prefix, countries) : std::nullopt;
    const bool recognized = prefix && (!prefixTags.empty() || (colonLength != 0 && prefixCountry));
    Text title;
    if (recognized) {
        title = Text(trim(classified.substr(colonLength != 0 && delimiter == View::npos ?
            colonLength : delimiter + 3)));
        // A supplementary-plane character could be a Unicode decimal digit in
        // Android's regex engine. Only the start of a recognized title can be
        // interpreted as an ordinal; preserve those cases with the oracle.
        if (!title.empty() && title.front() >= 0xd800 && title.front() <= 0xdbff) return Fields();
        size_t digits = 0;
        while (digits < title.size() && digit(title[digits])) ++digits;
        if (digits <= 4 && digits < title.size() && title[digits] >= 0xd800 && title[digits] <= 0xdbff) {
            return Fields();
        }
        if (digits >= 1 && digits <= 4 && digits + 1 < title.size() &&
            (title[digits] == u'.' || title[digits] == u')') && space(title[digits + 1])) {
            size_t end = digits + 2;
            while (end < title.size() && space(title[end])) ++end;
            title.erase(0, end);
        }
    } else title = Text(classified);
    std::optional<Text> parsedCountry = colonLength != 0 ? prefixCountry : std::nullopt;
    std::optional<Text> year;
    for (;;) {
        if (title.empty() || title.back() != u')') break;
        const auto opening = title.rfind(u'(');
        if (opening == Text::npos) break;
        View token(title.data() + opening + 1, title.size() - opening - 2);
        for (const auto c : token) if (c > 127) return Fields();
        bool removed = false;
        if (!parsedCountry && token.size() >= 2 && token.size() <= 3 &&
            std::all_of(token.begin(), token.end(), letter)) {
            auto code = country(token, countries);
            if (code) { parsedCountry = std::move(code); removed = true; }
        }
        if (!removed && !year && token.size() == 4 && std::all_of(token.begin(), token.end(), digit)) {
            int value = 0;
            for (const auto c : token) value = value * 10 + (c - u'0');
            if (value >= 1870 && value <= 2200) { year = Text(token); removed = true; }
        }
        if (!removed) break;
        title.erase(opening);
        trimEnd(title);
    }
    std::vector<Tag> technicalTags;
    if (recognized || vip) {
        constexpr View technical = u"|8K|4K|UHD|FHD|HD|SD|3840P|2160P|1080P|720P|HEVC|H265|H264|RAW|";
        size_t end = title.size();
        while (end > 0) {
            const auto precedingSpace = title.rfind(u' ', end - 1);
            if (precedingSpace == Text::npos) break;
            const auto token = uppercase(View(title).substr(precedingSpace + 1, end - precedingSpace - 1));
            if (!member(technical, token) || token.empty()) break;
            if (auto tag = parseTag(token)) technicalTags.push_back(std::move(*tag));
            end = precedingSpace;
        }
        if (!technicalTags.empty()) {
            title.resize(end);
            trimEnd(title);
            std::reverse(technicalTags.begin(), technicalTags.end());
        }
    }
    std::vector<Tag> tags;
    if (vip) tags.push_back(Tag{u"VIP", u'2'});
    for (auto& tag : prefixTags) addDistinct(tags, std::move(tag));
    for (auto& tag : technicalTags) addDistinct(tags, std::move(tag));
    Text packedTags;
    for (const auto& tag : tags) {
        if (!packedTags.empty()) packedTags.push_back(u'|');
        packedTags.push_back(tag.kind);
        packedTags.append(tag.value);
    }
    result[0] = title.empty() ? raw : std::move(title);
    result[1] = recognized ? std::move(prefix) : (vip ? std::optional<Text>(u"VIP") : std::nullopt);
    result[2] = year;
    result[3] = parsedCountry;
    result[4] = std::move(packedTags);
    if (recognized && (year || parsedCountry)) result[5] = u"0.9";
    else if (recognized) result[5] = u"0.82";
    else if (vip) result[5] = u"0.99";
    else if (year || parsedCountry) result[5] = u"0.72";
    return result;
}

class StringChars {
public:
    StringChars(JNIEnv* env, jstring value) : env_(env), value_(value),
        length_(env->GetStringLength(value)), chars_(env->GetStringChars(value, nullptr)) {}
    ~StringChars() { if (chars_) env_->ReleaseStringChars(value_, chars_); }
    bool valid() const { return chars_ != nullptr; }
    View view() const { return View(reinterpret_cast<const char16_t*>(chars_), length_); }
private:
    JNIEnv* env_;
    jstring value_;
    jsize length_;
    const jchar* chars_;
};
void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    const auto exception = env->FindClass(type);
    if (exception != nullptr) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
}
}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_dev_mohamed_openiptv_domain_NativeTitleParser_nativeParseBatch(
    JNIEnv* env, jobject /* receiver */, jobjectArray titles, jstring countries) {
    try {
        if (titles == nullptr || countries == nullptr) {
            throwJava(env, "java/lang/IllegalArgumentException", "Native title batch must not be null");
            return nullptr;
        }
        const jsize count = env->GetArrayLength(titles);
        if (count > kMaxBatchSize) {
            throwJava(env, "java/lang/IllegalArgumentException", "Native title batch exceeds 256 rows");
            return nullptr;
        }
        const StringChars countryChars(env, countries);
        if (!countryChars.valid()) return nullptr;
        const auto stringClass = env->FindClass("java/lang/String");
        if (stringClass == nullptr) return nullptr;
        const auto output = env->NewObjectArray(count * kFieldsPerTitle, stringClass, nullptr);
        env->DeleteLocalRef(stringClass);
        if (output == nullptr) return nullptr;
        for (jsize row = 0; row < count; ++row) {
            const auto input = static_cast<jstring>(env->GetObjectArrayElement(titles, row));
            if (env->ExceptionCheck()) return nullptr;
            if (input == nullptr) {
                throwJava(env, "java/lang/IllegalArgumentException", "Native title batch contains null");
                return nullptr;
            }
            Fields fields;
            {
                const StringChars inputChars(env, input);
                if (!inputChars.valid()) { env->DeleteLocalRef(input); return nullptr; }
                fields = parse(inputChars.view(), countryChars.view());
            }
            env->DeleteLocalRef(input);
            for (jsize field = 0; field < kFieldsPerTitle; ++field) {
                if (!fields[field]) continue;
                const auto& value = *fields[field];
                const auto outputString = env->NewString(reinterpret_cast<const jchar*>(value.data()),
                    static_cast<jsize>(value.size()));
                if (outputString == nullptr) return nullptr;
                env->SetObjectArrayElement(output, row * kFieldsPerTitle + field, outputString);
                env->DeleteLocalRef(outputString);
                if (env->ExceptionCheck()) return nullptr;
            }
        }
        return output;
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Native title parser allocation failed");
    } catch (const std::exception&) {
        throwJava(env, "java/lang/IllegalStateException", "Native title parser failed");
    } catch (...) {
        throwJava(env, "java/lang/IllegalStateException", "Unexpected native title parser failure");
    }
    return nullptr;
}
