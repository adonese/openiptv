package main

import (
	"slices"
	"strings"
)

// Movies and series are browsed by one fixed genre vocabulary. Ids are stable
// API values; names are English display names. Live channels keep the live
// directory's own genres (live_directory_names.go).
type mediaGenre struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

var mediaGenres = []mediaGenre{
	{"action", "Action"}, {"adventure", "Adventure"}, {"animation", "Animation"}, {"anime", "Anime"},
	{"comedy", "Comedy"}, {"crime", "Crime"}, {"documentary", "Documentary"}, {"drama", "Drama"},
	{"family", "Family"}, {"fantasy", "Fantasy"}, {"history", "History"}, {"horror", "Horror"},
	{"kids", "Kids"}, {"music", "Music"}, {"mystery", "Mystery"}, {"reality", "Reality"},
	{"romance", "Romance"}, {"science_fiction", "Sci-Fi"}, {"sport", "Sport"}, {"talk", "Talk"},
	{"thriller", "Thriller"}, {"war", "War"}, {"western", "Western"},
}

// A work carries at most this many genres, most relevant first.
const maximumMediaGenres = 3

var mediaGenreOrder = func() map[string]int {
	order := make(map[string]int, len(mediaGenres))
	for index, genre := range mediaGenres {
		order[genre.ID] = index
	}
	return order
}()

func mediaGenreKnown(id string) bool {
	_, found := mediaGenreOrder[id]
	return found
}

func mediaGenreName(id string) string {
	if index, found := mediaGenreOrder[id]; found {
		return mediaGenres[index].Name
	}
	return ""
}

// mediaGenreDisplay joins genre names the way a card shows them: "Drama / Crime".
func mediaGenreDisplay(ids []string) string {
	names := make([]string, 0, len(ids))
	for _, id := range ids {
		if name := mediaGenreName(id); name != "" {
			names = append(names, name)
		}
	}
	return strings.Join(names, " / ")
}

// Genre words as the provider, TMDB (movie and TV lists, English and the
// languages provider listings use) and the model write them, folded by
// genreWords: lower case, accents and Arabic hamza removed. A value maps to up
// to two ids; an empty value is a known word that names no genre ("TV Movie").
var mediaGenreWords = map[string][]string{}

func init() {
	for _, row := range []struct {
		ids   string
		words string
	}{
		{"action", `action|actions|action film|action movies|martial arts|superhero|accion|acao|aksiyon|azione|δραση|اكشن|حركة|حركه|حركي`},
		{"adventure", `adventure|adventures|aventure|aventura|aventuras|macera|abenteuer|avventura|περιπετεια|مغامرة|مغامره|مغامرات`},
		{"action adventure", `action & adventure|action and adventure|action adventure`},
		{"animation", `animation|animated|animations|cartoon|cartoons|animacion|animacao|animasyon|zeichentrick|animazione|κινουμενα σχεδια|رسوم متحركة|رسوم متحركه|كرتون|كارتون`},
		{"anime", `anime|animes|anm|انمي|انيمي|انمى`},
		{"comedy", `comedy|comedies|comedie|comedia|komedi|komodie|commedia|stand up|κωμωδια|كوميدي|كوميديا|كوميدية|كوميديه|كوميدى`},
		{"comedy drama", `comedie dramatique|dramedy|comedy drama|كوميديا دراما`},
		{"crime", `crime|crimes|policier|krimi|suc|polizesco|criminal|noir|αστυνομικη|αστυνομικο|جريمة|جريمه|جرائم|بوليسي`},
		{"documentary", `documentary|documentaries|docu|documentaire|documental|documentario|belgesel|dokumentation|dokumentarfilm|ντοκιμαντερ|وثائقي|وثائقية|وثائقيه|وثائقى`},
		{"drama", `drama|dramas|drame|dram|dramma|soap|telenovela|δραμα|دراما|درامي|درامى|تراجيدي`},
		{"family", `family|familial|famille|familia|aile|familie|famiglia|οικογενειακη|عائلي|عائلية|عائليه|عائلى|اسري|اسرية`},
		{"fantasy", `fantasy|fantastique|fantasia|fantastik|φαντασιας|φαντασια|فانتازيا|فانتازي|خيال|خيالي`},
		{"science_fiction fantasy", `sci fi & fantasy|sci fi and fantasy|science fiction & fantasy`},
		{"history", `history|historical|histoire|historique|historia|tarih|historisch|storico|biography|biographie|ιστορικη|تاريخي|تاريخ|تاريخية|تاريخيه|سيرة|سيره`},
		{"horror", `horror|horreur|epouvante|epouvante horreur|terror|korku|orrore|τρομου|τρομος|رعب`},
		{"kids", `kids|kid|children|childrens|enfants|jeunesse|ninos|infantil|cocuk|kinder|bambini|παιδικα|اطفال|الاطفال|طفل`},
		{"music", `music|musical|musique|musica|muzik|musik|μουσικη|موسيقي|موسيقى|موسيقية|موسيقيه|غنائي`},
		{"mystery", `mystery|mysteries|mystere|misterio|gizem|mistero|μυστηριου|غموض|لغز`},
		{"reality", `reality|reality tv|reality show|game show|tele realite|τηλεπαιχνιδι|تلفزيون الواقع`},
		{"romance", `romance|romantic|romantique|romantico|romantik|romantizm|liebesfilm|ρομαντικη|رومانسي|رومانسية|رومانسيه|رومانسى|رومانس|حب`},
		{"science_fiction", `science fiction|sci fi|scifi|science fiction film|ciencia ficcion|ficcao cientifica|bilim kurgu|fantascienza|επιστημονικη φαντασια|خيال علمي`},
		{"sport", `sport|sports|deportes|esporte|spor|رياضة|رياضه|رياضي|رياضية|رياضيه`},
		{"talk", `talk|talk show|talkshow|حواري|حوارية|حواريه|توك شو`},
		{"thriller", `thriller|thrillers|suspense|suspenso|gerilim|spy|psychological thriller|θριλερ|اثارة|اثاره|تشويق|اثاره وتشويق`},
		{"war", `war|war & politics|war and politics|guerre|guerra|savas|kriegsfilm|krieg|πολεμικη|حرب|حربي|حربية|حربيه|حروب`},
		{"western", `western|westerns|vahsi bati|vahsi batı|γουεστερν|ويسترن`},
		// Known words that name no genre of the vocabulary.
		{"", `tv movie|telefilm|news|politics|movie|movies|film|films|series|serie|tv|show|other|others|general|vod|new|افلام|فيلم|مسلسل|مسلسلات`},
	} {
		ids := strings.Fields(row.ids)
		for _, word := range strings.Split(row.words, "|") {
			key := strings.Join(genreWords(word), " ")
			if key != "" {
				mediaGenreWords[key] = ids
			}
		}
	}
}

// genreWords folds text into words: lower case, without accents, Arabic
// hamza or diacritics, punctuation split ("Sci-Fi" is "sci fi").
func genreWords(value string) []string {
	return normalizedFootballWords(value)
}

// mapGenreText maps free genre text ("Action, Thriller", "دراما ,جريمة",
// "Sci-Fi & Fantasy", "Comedy Drama") to vocabulary ids in order. Each part
// between separators is matched whole first, then by its two-word and
// single-word phrases.
func mapGenreText(text string) []string {
	var ids []string
	add := func(values []string) {
		for _, id := range values {
			if id != "" && !slices.Contains(ids, id) {
				ids = append(ids, id)
			}
		}
	}
	for _, part := range strings.FieldsFunc(text, func(r rune) bool {
		return r == ',' || r == ';' || r == '|' || r == '/' || r == '،' || r == '\n'
	}) {
		words := genreWords(part)
		if len(words) == 0 {
			continue
		}
		if mapped, found := mediaGenreWords[strings.Join(words, " ")]; found {
			add(mapped)
			continue
		}
		for index := 0; index < len(words); {
			if index+1 < len(words) {
				if mapped, found := mediaGenreWords[words[index]+" "+words[index+1]]; found {
					add(mapped)
					index += 2
					continue
				}
			}
			add(mediaGenreWords[words[index]])
			index++
		}
	}
	return ids
}

// genreTextSaysAnime reports provider text that names anime outright:
// "ANIME", "انمي", or the provider's ANM section code ("AR-ANM-S").
func genreTextSaysAnime(text string) bool {
	for _, word := range genreWords(text) {
		if ids := mediaGenreWords[word]; len(ids) == 1 && ids[0] == "anime" {
			return true
		}
	}
	return false
}

// mediaGenreCopy is one provider copy of a work, best copy first.
type mediaGenreCopy struct {
	// Genre is the listing's genre, or the cached details' for a movie
	// whose listing has none.
	Genre    string
	Category string
	Name     string
}

// mediaGenreFacts are a work's stored genre facts.
type mediaGenreFacts struct {
	TMDBGenres []string
	Language   string
	Country    string
	AIGenres   []string
}

// resolveWorkGenres decides a work's genres: TMDB's first, then the first
// copy whose own genre text maps, then the first copy whose category name
// does, then the model's. Anime is added, first, when TMDB has Japanese
// animation or a copy's genre, category or section code says anime.
func resolveWorkGenres(facts mediaGenreFacts, copies []mediaGenreCopy) []string {
	ids := mapGenreText(strings.Join(facts.TMDBGenres, "|"))
	anime := slices.Contains(ids, "animation") &&
		(strings.EqualFold(facts.Language, "ja") || strings.EqualFold(facts.Country, "JP"))
	for _, copy := range copies {
		_, description := splitCategoryName(copy.Category)
		if genreTextSaysAnime(copy.Genre) || genreTextSaysAnime(description) ||
			genreTextSaysAnime(strings.Join(editionPrefixTokens(copy.Name), " ")) {
			anime = true
		}
	}
	if len(ids) == 0 {
		for _, copy := range copies {
			if ids = mapGenreText(copy.Genre); len(ids) > 0 {
				break
			}
		}
	}
	if len(ids) == 0 {
		for _, copy := range copies {
			_, description := splitCategoryName(copy.Category)
			if ids = mapGenreText(description); len(ids) > 0 {
				break
			}
		}
	}
	if len(ids) == 0 {
		ids = mapGenreText(strings.Join(facts.AIGenres, "|"))
	}
	if anime {
		ids = append([]string{"anime"}, ids...)
	}
	result := make([]string, 0, maximumMediaGenres)
	for _, id := range ids {
		if mediaGenreKnown(id) && !slices.Contains(result, id) {
			result = append(result, id)
			if len(result) == maximumMediaGenres {
				break
			}
		}
	}
	return result
}

// fillMediaGenreDisplay shows the resolved genres when the provider's own
// genre text is empty, or in another script than a Latin title (a Greek
// "Δράμα" on an English film).
func fillMediaGenreDisplay(media *Media) {
	if media == nil || len(media.Genres) == 0 {
		return
	}
	title := strings.TrimSpace(media.Presentation.DisplayTitle)
	if title == "" {
		title = media.Name
	}
	genre := strings.TrimSpace(media.Genre)
	if genre == "" || (latinTitled(title) && predominantlyNonLatin(genre)) {
		media.Genre = mediaGenreDisplay(media.Genres)
	}
}

// parseStoredMediaGenres reads the comma-joined ids media_genre_state keeps.
func parseStoredMediaGenres(value string) []string {
	if value == "" {
		return nil
	}
	var ids []string
	for _, id := range strings.Split(value, ",") {
		if mediaGenreKnown(id) {
			ids = append(ids, id)
		}
	}
	return ids
}
