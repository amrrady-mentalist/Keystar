package com.example.customkeyboard

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Collections
import java.util.LinkedHashSet
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.ln
import kotlin.math.min

/**
 * Intelligent bilingual suggestion & correction engine:
 * Priority 1: Full word completion while writing (e.g., "foo" -> "food", "football", "foot", "footage")
 * Priority 2: Next-word prediction after space (e.g., "foot " -> "and", "it", "prints", "ball", "\uD83E\uDDB6", "\uD83D\uDC63")
 * Priority 3: Typo detection & spell-correction with auto-replace (e.g., "fot" -> "foot", "for", "fit")
 * Priority 4: Contraction & punctuation formatting (e.g., "lets" -> "let's", "dont" -> "don't", "cant" -> "can't")
 * Plus: Morphological expansion (past/present/future/plurals) and offline contextual emojis.
 */
object Dictionary {

    private const val TAG = "Dictionary"

    // Area 4 — suggestion-engine tuning (2026-12-01). Each constant is the
    // single rollback point for its change; see ENGINE_NOTES.md.
    // SINGLE_LETTER_PREFIX_LIMIT: how many frequency-ordered candidates a
    // 1-letter prefix takes from enFrequentEntries / arFrequentEntries
    // (getContextualSuggestions §B). The alphabetical scan caps at 3500,
    // so "s" (17,550 words) could never reach "so" (9,160th) / "should"
    // (6,014th) / "see" (3,515th). 40 gives the joint scorer room while
    // keeping the candidate pool small (pool is 64).
    private const val SINGLE_LETTER_PREFIX_LIMIT = 40
    // SymSpell delete-index budget. English raised 25,000 -> 45,000 so
    // ranks 25,001-45,000 can be typo corrections, not just prefix
    // completions. Arabic kept at 15,000 (dict is ~1,700 words).
    // MEDIUM RISK: delete-index memory + load time grow with this number;
    // measure the load log on-device and roll back to 25000 if slow.
    private const val EN_SYMSPELL_MAX_INDEXED_WORDS = 45000
    private const val AR_SYMSPELL_MAX_INDEXED_WORDS = 15000
    // Learning weights live in UserHabitsManager (SUGGESTION_TAP_WEIGHT = 3,
    // TYPED_WORD_WEIGHT = 1); recordUsedWord passes them through.

    data class SuggestionItem(
        val text: String,
        val isEmoji: Boolean,
        val isNextWord: Boolean = false,
        val isPrimary: Boolean = false,
        val isCorrection: Boolean = false
    )

    private class Entry(val key: String, val word: String, val rank: Int)

    @Volatile
    private var isLoaded = false
    @Volatile
    private var isLoading = false

    private var enKeys: Array<String> = emptyArray()
    private var enEntries: Array<Entry> = emptyArray()
    private var enFrequentEntries: Array<Entry> = emptyArray()
    private var enLetterMap: Map<Char, List<Entry>> = emptyMap()
    private var enWordSet: HashSet<String> = HashSet()
    @Volatile
    private var enSymSpell: SymSpellIndex? = null

    private var arKeys: Array<String> = emptyArray()
    private var arEntries: Array<Entry> = emptyArray()
    private var arFrequentEntries: Array<Entry> = emptyArray()
    private var arLetterMap: Map<Char, List<Entry>> = emptyMap()
    private var arWordSet: HashSet<String> = HashSet()
    @Volatile
    private var arSymSpell: SymSpellIndex? = null

    private var emojiMap: Map<String, List<String>> = emptyMap()
    private var nextWordsMap: Map<String, List<String>> = emptyMap()

    // QWERTY keyboard neighbor keys for typo detection
    private val qwertyNeighbors = mapOf(
        'a' to charArrayOf('q', 'w', 's', 'z'),
        'b' to charArrayOf('v', 'g', 'h', 'n'),
        'c' to charArrayOf('x', 'd', 'f', 'v'),
        'd' to charArrayOf('s', 'e', 'r', 'f', 'c', 'x'),
        'e' to charArrayOf('w', 'r', 's', 'd'),
        'f' to charArrayOf('d', 'r', 't', 'g', 'v', 'c'),
        'g' to charArrayOf('f', 't', 'y', 'h', 'b', 'v'),
        'h' to charArrayOf('g', 'y', 'u', 'j', 'n', 'b'),
        'i' to charArrayOf('u', 'o', 'j', 'k'),
        'j' to charArrayOf('h', 'u', 'i', 'k', 'm', 'n'),
        'k' to charArrayOf('j', 'i', 'o', 'l', 'm'),
        'l' to charArrayOf('k', 'o', 'p'),
        'm' to charArrayOf('n', 'j', 'k'),
        'n' to charArrayOf('b', 'h', 'j', 'm'),
        'o' to charArrayOf('i', 'p', 'k', 'l'),
        'p' to charArrayOf('o', 'l'),
        'q' to charArrayOf('w', 'a'),
        'r' to charArrayOf('e', 't', 'd', 'f'),
        's' to charArrayOf('a', 'w', 'e', 'd', 'x', 'z'),
        't' to charArrayOf('r', 'y', 'f', 'g'),
        'u' to charArrayOf('y', 'i', 'h', 'j'),
        'v' to charArrayOf('c', 'f', 'g', 'b'),
        'w' to charArrayOf('q', 'e', 'a', 's'),
        'x' to charArrayOf('z', 's', 'd', 'c'),
        'y' to charArrayOf('t', 'u', 'g', 'h'),
        'z' to charArrayOf('a', 's', 'x')
    )

    // Recent user words
    private val recentUserWords = Collections.synchronizedSet(LinkedHashSet<String>())

    private val executor = Executors.newSingleThreadExecutor()

    // Common Contractions mapping (Priority 4)
    private val contractionsMap = mapOf(
        "its" to "it's",
        "hadnt" to "hadn't",
        "dont" to "don't",
        "cant" to "can't",
        "wont" to "won't",
        "didnt" to "didn't",
        "isnt" to "isn't",
        "arent" to "aren't",
        "wasnt" to "wasn't",
        "werent" to "weren't",
        "hasnt" to "hasn't",
        "havent" to "haven't",
        "doesnt" to "doesn't",
        "wouldnt" to "wouldn't",
        "shouldnt" to "shouldn't",
        "couldnt" to "couldn't",
        "mustnt" to "mustn't",
        "neednt" to "needn't",
        "darent" to "daren't",
        "shant" to "shan't",
        "mightnt" to "mightn't",
        "oughtnt" to "oughtn't",
        "im" to "I'm",
        "youre" to "you're",
        "hes" to "he's",
        "shes" to "she's",
        "theyre" to "they're",
        "were" to "we're",
        "ive" to "I've",
        "youve" to "you've",
        "weve" to "we've",
        "theyve" to "they've",
        "ill" to "I'll",
        "youll" to "you'll",
        "hell" to "he'll",
        "shell" to "she'll",
        "theyll" to "they'll",
        "well" to "we'll",
        "id" to "I'd",
        "youd" to "you'd",
        "hed" to "he'd",
        "shed" to "she'd",
        "theyd" to "they'd",
        "wed" to "we'd",
        "thats" to "that's",
        "whats" to "what's",
        "whos" to "who's",
        "wheres" to "where's",
        "whens" to "when's",
        "whys" to "why's",
        "hows" to "how's",
        "theres" to "there's",
        "heres" to "here's",
        "lets" to "let's",
        "whove" to "who've",
        "whatll" to "what'll",
        "whatve" to "what've",
        "thereve" to "there've",
        "therell" to "there'll",
        "couldve" to "could've",
        "shouldve" to "should've",
        "wouldve" to "would've",
        "mightve" to "might've",
        "mustve" to "must've",
        "itll" to "it'll",
        "thatll" to "that'll",
        "howd" to "how'd",
        "howll" to "how'll",
        "whered" to "where'd",
        "whod" to "who'd",
        "wholl" to "who'll",
        "whyd" to "why'd",
        "cmon" to "c'mon",
        "maam" to "ma'am",
        "oclock" to "o'clock",
        "yall" to "y'all",
        "aint" to "ain't",
        "gonna" to "going to",
        "wanna" to "want to",
        "gotta" to "got to",
        "kinda" to "kind of",
        "sorta" to "sort of",
        "dunno" to "don't know",
        "lemme" to "let me",
        "gimme" to "give me"
    )

    fun matchCasing(source: String, target: String): String {
        if (source.isEmpty() || target.isEmpty()) return target
        if (source.all { it.isUpperCase() }) return target.uppercase()
        if (source[0].isUpperCase()) {
            return target.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
        return target
    }

    // Common typos / misspelled word overrides (Priority 3)
    private val commonTypoOverrides = mapOf(
        "habet" to listOf("habit"),
        "habets" to listOf("habits"),
        "inhancment" to listOf("enhancement"),
        "inhancments" to listOf("enhancements"),
        "inhance" to listOf("enhance"),
        "inhancing" to listOf("enhancing"),
        "writting" to listOf("writing"),
        "relevent" to listOf("relevant"),
        "relevently" to listOf("relevantly"),
        "goverment" to listOf("government"),
        "neccessary" to listOf("necessary"),
        "necesary" to listOf("necessary"),
        "seperate" to listOf("separate"),
        "definately" to listOf("definitely"),
        "definitly" to listOf("definitely"),
        "untill" to listOf("until"),
        "occured" to listOf("occurred"),
        "wierd" to listOf("weird"),
        "recieve" to listOf("receive"),
        "recieved" to listOf("received"),
        "recieving" to listOf("receiving"),
        "tommorow" to listOf("tomorrow"),
        "tommorrow" to listOf("tomorrow"),
        "thier" to listOf("their", "there"),
        "beleive" to listOf("believe"),
        "truely" to listOf("truly"),
        "freind" to listOf("friend"),
        "peice" to listOf("piece"),
        "calender" to listOf("calendar"),
        "begining" to listOf("beginning"),
        "alot" to listOf("a lot"),
        "teh" to listOf("the"),
        "fot" to listOf("foot", "for", "fit", "dot", "got", "fat"),
        "agian" to listOf("again"),
        "becuase" to listOf("because"),
        "wich" to listOf("which"),
        "tset" to listOf("test"),
        "tseting" to listOf("testing"),
        "wodr" to listOf("word"),
        "halp" to listOf("help"),
        "plese" to listOf("please"),
        "thx" to listOf("thanks"),
        "tnx" to listOf("thanks"),
        "plz" to listOf("please"),
        "culd" to listOf("could"),
        "shuld" to listOf("should"),
        "wuld" to listOf("would"),
        "gud" to listOf("good"),
        "lov" to listOf("love"),
        "hapyt" to listOf("happy")
    )

    // Irregular verb forms table (English) for morphological expansion
    private val irregularEnglishForms = mapOf(
        "be" to listOf("is", "are", "was", "were", "been", "being"),
        "am" to listOf("was", "being", "been", "are"),
        "is" to listOf("was", "being", "been", "are"),
        "are" to listOf("were", "being", "been", "is"),
        "go" to listOf("going", "went", "gone", "goes"),
        "went" to listOf("go", "going", "gone", "goes"),
        "write" to listOf("writing", "wrote", "written", "writes", "writer"),
        "wrote" to listOf("write", "writing", "written", "writes"),
        "see" to listOf("seeing", "saw", "seen", "sees"),
        "saw" to listOf("see", "seeing", "seen", "sees"),
        "do" to listOf("doing", "did", "done", "does"),
        "did" to listOf("do", "doing", "done", "does"),
        "have" to listOf("having", "had", "has"),
        "had" to listOf("have", "having", "has"),
        "has" to listOf("have", "having", "had"),
        "make" to listOf("making", "made", "makes", "maker"),
        "made" to listOf("make", "making", "makes"),
        "take" to listOf("taking", "took", "taken", "takes"),
        "took" to listOf("take", "taking", "taken", "takes"),
        "think" to listOf("thinking", "thought", "thinks"),
        "thought" to listOf("think", "thinking", "thinks"),
        "know" to listOf("knowing", "knew", "known", "knows"),
        "knew" to listOf("know", "knowing", "known", "knows"),
        "get" to listOf("getting", "got", "gotten", "gets"),
        "got" to listOf("get", "getting", "gotten", "gets"),
        "say" to listOf("saying", "said", "says"),
        "said" to listOf("say", "saying", "says"),
        "come" to listOf("coming", "came", "comes"),
        "came" to listOf("come", "coming", "comes"),
        "give" to listOf("giving", "gave", "given", "gives"),
        "gave" to listOf("give", "giving", "given", "gives"),
        "find" to listOf("finding", "found", "finds"),
        "found" to listOf("find", "finding", "finds"),
        "tell" to listOf("telling", "told", "tells"),
        "told" to listOf("tell", "telling", "tells"),
        "feel" to listOf("feeling", "felt", "feels"),
        "felt" to listOf("feel", "feeling", "feels"),
        "leave" to listOf("leaving", "left", "leaves"),
        "left" to listOf("leave", "leaving", "leaves"),
        "put" to listOf("putting", "puts"),
        "mean" to listOf("meaning", "meant", "means"),
        "meant" to listOf("mean", "meaning", "means"),
        "keep" to listOf("keeping", "kept", "keeps"),
        "kept" to listOf("keep", "keeping", "keeps"),
        "let" to listOf("let's", "letting", "lets", "letter"),
        "begin" to listOf("beginning", "began", "begun", "begins"),
        "began" to listOf("begin", "beginning", "begun", "begins"),
        "show" to listOf("showing", "showed", "shown", "shows"),
        "hear" to listOf("hearing", "heard", "hears"),
        "heard" to listOf("hear", "hearing", "hears"),
        "run" to listOf("running", "ran", "runs", "runner"),
        "ran" to listOf("run", "running", "runs"),
        "bring" to listOf("bringing", "brought", "brings"),
        "brought" to listOf("bring", "bringing", "brings"),
        "buy" to listOf("buying", "bought", "buys", "buyer"),
        "bought" to listOf("buy", "buying", "buys"),
        "teach" to listOf("teaching", "taught", "teaches", "teacher"),
        "taught" to listOf("teach", "teaching", "teaches"),
        "drive" to listOf("driving", "drove", "driven", "drives", "driver"),
        "drove" to listOf("drive", "driving", "driven", "drives"),
        "eat" to listOf("eating", "ate", "eaten", "eats"),
        "ate" to listOf("eat", "eating", "eaten", "eats"),
        "drink" to listOf("drinking", "drank", "drunk", "drinks"),
        "drank" to listOf("drink", "drinking", "drunk", "drinks"),
        "sleep" to listOf("sleeping", "slept", "sleeps"),
        "slept" to listOf("sleep", "sleeping", "sleeps"),
        "win" to listOf("winning", "won", "wins", "winner"),
        "won" to listOf("win", "winning", "wins"),
        "send" to listOf("sending", "sent", "sends"),
        "sent" to listOf("send", "sending", "sends"),
        "build" to listOf("building", "built", "builds", "builder"),
        "built" to listOf("build", "building", "builds"),
        "understand" to listOf("understanding", "understood", "understands"),
        "understood" to listOf("understand", "understanding", "understands"),
        "speak" to listOf("speaking", "spoke", "spoken", "speaks", "speaker"),
        "spoke" to listOf("speak", "speaking", "spoken", "speaks"),
        "spend" to listOf("spending", "spent", "spends"),
        "spent" to listOf("spend", "spending", "spends"),
        "grow" to listOf("growing", "grew", "grown", "grows"),
        "grew" to listOf("grow", "growing", "grown", "grows"),
        "meet" to listOf("meeting", "met", "meets"),
        "met" to listOf("meet", "meeting", "meets"),
        "pay" to listOf("paying", "paid", "pays"),
        "paid" to listOf("pay", "paying", "pays"),
        "stand" to listOf("standing", "stood", "stands"),
        "stood" to listOf("stand", "standing", "stands"),
        "lose" to listOf("losing", "lost", "loses", "loser"),
        "lost" to listOf("lose", "losing", "loses")
    )

    // Arabic morphological derivations
    private val arabicMorphologyMap = mapOf(
        "\u0643\u062a\u0628" to listOf("\u064a\u0643\u062a\u0628", "\u0643\u0627\u062a\u0628", "\u0645\u0643\u062a\u0648\u0628", "\u0643\u062a\u0627\u0628\u0629", "\u0643\u062a\u0627\u0628", "\u0643\u062a\u0628\u062a", "\u0633\u064a\u0643\u062a\u0628"),
        "\u0644\u0639\u0628" to listOf("\u064a\u0644\u0639\u0628", "\u0644\u0627\u0639\u0628", "\u0644\u0639\u0628\u0629", "\u0644\u0639\u0628\u062a", "\u0633\u064a\u0644\u0639\u0628", "\u0623\u0644\u0639\u0627\u0628"),
        "\u0639\u0645\u0644" to listOf("\u064a\u0639\u0645\u0644", "\u0639\u0627\u0645\u0644", "\u0645\u0639\u0645\u0648\u0644", "\u0639\u0645\u0644\u062a", "\u0633\u064a\u0639\u0645\u0644", "\u0623\u0639\u0645\u0627\u0644"),
        "\u062d\u0632\u0646" to listOf("\u064a\u062d\u0632\u0646", "\u062d\u0632\u064a\u0646", "\u062d\u0632\u064a\u0646\u0629", "\u062d\u0632\u0646\u062a", "\u0623\u062d\u0632\u0627\u0646"),
        "\u0641\u0631\u062d" to listOf("\u064a\u0641\u0631\u062d", "\u0641\u0631\u062d\u0627\u0646", "\u0641\u0631\u062d\u0627\u0646\u0629", "\u0641\u0631\u062d\u062a", "\u0623\u0641\u0631\u0627\u062d"),
        "\u062d\u0628" to listOf("\u064a\u062d\u0628", "\u062d\u0628\u064a\u0628", "\u062d\u0628\u064a\u0628\u064a", "\u062d\u0628\u064a\u0628\u062a\u064a", "\u062d\u0628\u064a\u062a", "\u0645\u062d\u0628\u0629"),
        "\u0634\u0643\u0631" to listOf("\u064a\u0634\u0643\u0631", "\u0634\u0643\u0631\u0627", "\u0634\u0627\u0643\u0631", "\u0645\u0634\u0643\u0648\u0631", "\u0634\u0643\u0631\u062a"),
        "\u0633\u062d\u0631" to listOf("\u064a\u0633\u062d\u0631", "\u0633\u0627\u062d\u0631", "\u0645\u0633\u062d\u0648\u0631", "\u0633\u062d\u0631\u064a\u0629", "\u0633\u062d\u0631\u064a"),
        "\u062a\u0633\u062a" to listOf("\u062a\u0633\u062a\u0646\u062c", "\u062a\u0633\u062a\u0627\u062a", "\u062a\u0633\u062a\u0631\u062a"),
        "\u0637\u0644\u0628" to listOf("\u064a\u0637\u0644\u0628", "\u0637\u0627\u0644\u0628", "\u0645\u0637\u0644\u0648\u0628", "\u0637\u0644\u0628\u062a", "\u0637\u0644\u0628\u0627\u062a"),
        "\u062f\u0631\u0633" to listOf("\u064a\u062f\u0631\u0633", "\u062f\u0627\u0631\u0633", "\u0645\u062f\u0631\u0648\u0633", "\u062f\u0631\u0627\u0633\u0629", "\u062f\u0631\u0633\u062a"),
        "\u0634\u0631\u0628" to listOf("\u064a\u0634\u0631\u0628", "\u0634\u0627\u0631\u0628", "\u0645\u0634\u0631\u0648\u0628", "\u0634\u0631\u0628\u062a", "\u0645\u0634\u0631\u0648\u0628\u0627\u062a"),
        "\u0623\u0643\u0644" to listOf("\u064a\u0623\u0643\u0644", "\u0622\u0643\u0644", "\u0645\u0623\u0643\u0648\u0644", "\u0623\u0643\u0644\u062a", "\u0645\u0623\u0643\u0648\u0644\u0627\u062a"),
        "\u0646\u0648\u0645" to listOf("\u064a\u0646\u0627\u0645", "\u0646\u0627\u0626\u0645", "\u0646\u0645\u062a", "\u0645\u0646\u0627\u0645"),
        "\u0645\u0634\u0649" to listOf("\u064a\u0645\u0634\u064a", "\u0645\u0627\u0634\u064a", "\u0645\u0634\u064a\u062a", "\u0645\u0634\u0648\u0627\u0631"),
        "\u062c\u0631\u0649" to listOf("\u064a\u062c\u0631\u064a", "\u062c\u0627\u0631\u064a", "\u062c\u0631\u064a\u062a"),
        "\u0633\u0623\u0644" to listOf("\u064a\u0633\u0623\u0644", "\u0633\u0627\u0626\u0644", "\u0645\u0633\u0624\u0648\u0644", "\u0633\u0623\u0644\u062a", "\u0623\u0633\u0626\u0644\u0629"),
        "\u0639\u0644\u0645" to listOf("\u064a\u0639\u0644\u0645", "\u0639\u0627\u0644\u0645", "\u0645\u0639\u0644\u0648\u0645", "\u0639\u0644\u0645\u062a", "\u0639\u0644\u0648\u0645"),
        "\u0642\u0627\u0644" to listOf("\u064a\u0642\u0648\u0644", "\u0642\u0627\u0626\u0644", "\u0642\u0644\u062a", "\u0633\u0623\u0642\u0648\u0644"),
        "\u0631\u0627\u062d" to listOf("\u064a\u0631\u0648\u062d", "\u0631\u0627\u064a\u062d", "\u0631\u0648\u062d\u062a"),
        "\u0634\u0627\u0641" to listOf("\u064a\u0634\u0648\u0641", "\u0634\u0627\u064a\u0641", "\u0634\u0648\u0641\u062a"),
        "\u0639\u0631\u0641" to listOf("\u064a\u0639\u0631\u0641", "\u0639\u0627\u0631\u0641", "\u0639\u0631\u0641\u062a"),
        "\u0641\u0647\u0645" to listOf("\u064a\u0641\u0647\u0645", "\u0641\u0627\u0647\u0645", "\u0641\u0647\u0645\u062a"),
        "\u0633\u0645\u0639" to listOf("\u064a\u0633\u0645\u0639", "\u0633\u0627\u0645\u0639", "\u0633\u0645\u0639\u062a"),
        "\u0641\u062a\u062d" to listOf("\u064a\u0641\u062a\u062d", "\u0641\u0627\u062a\u062d", "\u0645\u0641\u062a\u0648\u062d", "\u0641\u062a\u062d\u062a")
    )

    /**
     * Attempts to open an asset reader for both compressed (.gz) and uncompressed asset variants.
     */
    private fun openAssetReader(appContext: Context, baseName: String): BufferedReader? {
        // 1. Try exact name (e.g. dict_en.txt, emoji_map.json)
        try {
            val inStream = appContext.assets.open(baseName)
            if (baseName.endsWith(".gz")) {
                return BufferedReader(InputStreamReader(GZIPInputStream(inStream), Charsets.UTF_8))
            }
            return BufferedReader(InputStreamReader(inStream, Charsets.UTF_8))
        } catch (_: Exception) {}

        // 2. If name had .gz, try without .gz
        if (baseName.endsWith(".gz")) {
            val plain = baseName.removeSuffix(".gz")
            try {
                val inStream = appContext.assets.open(plain)
                return BufferedReader(InputStreamReader(inStream, Charsets.UTF_8))
            } catch (_: Exception) {}
        }

        // 3. If name didn't have .gz, try with .gz
        if (!baseName.endsWith(".gz")) {
            try {
                val inStream = appContext.assets.open("$baseName.gz")
                return BufferedReader(InputStreamReader(GZIPInputStream(inStream), Charsets.UTF_8))
            } catch (_: Exception) {}
        }

        return null
    }

    /**
     * Initializes all bilingual dictionaries, transitions, and emoji mapping.
     */
    fun init(context: Context) {
        if (isLoaded || isLoading) return
        isLoading = true
        val appContext = context.applicationContext
        UserHabitsManager.init(appContext)
        SelfDictionaryManager.init(appContext)

        executor.execute {
            // Area 4: load-time measurement. Watch logcat for these lines on
            // device; if English load + SymSpell build exceeds ~1 s on a
            // low-end phone, roll EN_SYMSPELL_MAX_INDEXED_WORDS back to 25000.
            val loadStartNs = System.nanoTime()
            try {
                // 1. Load English dictionary
                val enList = mutableListOf<String>()
                try {
                    openAssetReader(appContext, "dict_en.txt")?.use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val w = line!!.trim()
                            if (w.isNotEmpty()) enList.add(w)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Using fallback English words list", e)
                }

                if (enList.isEmpty()) {
                    enList.addAll(listOf(
                        "the", "be", "to", "of", "and", "a", "in", "that", "have", "I",
                        "it", "for", "not", "on", "with", "he", "as", "you", "do", "at",
                        "this", "but", "his", "by", "from", "they", "we", "say", "her", "she",
                        "foot", "feet", "food", "football", "footage", "footprint", "footwear",
                        "test", "testing", "tested", "tests", "tester",
                        "let", "lets", "let's", "letter", "letters", "little",
                        "sad", "sadness", "sadly", "happy", "happiness", "love", "loved", "loving",
                        "fire", "water", "car", "coffee", "tea", "magic", "magical", "secret",
                        "habit", "habits", "enhance", "enhancement", "enhancements", "write", "writing"
                    ))
                }

                val tempEnEntries = ArrayList<Entry>(enList.size)
                val tempEnSet = HashSet<String>(enList.size)
                for (i in enList.indices) {
                    val w = enList[i]
                    val lower = w.lowercase()
                    tempEnEntries.add(Entry(lower, w, i))
                    tempEnSet.add(lower)
                }
                val tempEnFrequent = tempEnEntries.take(min(tempEnEntries.size, 10000)).toTypedArray()
                val tempEnLetterMap = tempEnEntries.groupBy { it.key.firstOrNull() ?: ' ' }

                tempEnEntries.sortBy { it.key }
                val tempEnKeys = Array(tempEnEntries.size) { tempEnEntries[it].key }
                val tempEnWords = Array(tempEnEntries.size) { tempEnEntries[it].word }
                val tempEnRanks = IntArray(tempEnEntries.size) { tempEnEntries[it].rank }
                val tempEnArray = tempEnEntries.toTypedArray()
                val tempEnSymSpell = SymSpellIndex(tempEnKeys, tempEnWords, tempEnRanks, maxIndexedWords = EN_SYMSPELL_MAX_INDEXED_WORDS)
                Log.d(TAG, "Dictionary load: English ${tempEnEntries.size} words + SymSpell (indexed $EN_SYMSPELL_MAX_INDEXED_WORDS) in ${(System.nanoTime() - loadStartNs) / 1_000_000}ms")

                // 2. Load Arabic dictionary
                val arList = mutableListOf<String>()
                try {
                    openAssetReader(appContext, "dict_ar.txt")?.use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val w = line!!.trim()
                            if (w.isNotEmpty()) arList.add(w)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Using fallback Arabic words list", e)
                }

                if (arList.isEmpty()) {
                    arList.addAll(listOf(
                        "\u0627\u0644\u0644\u0647", "\u0641\u064a", "\u0645\u0646", "\u0639\u0644\u0649", "\u0645\u0627", "\u0623\u0646", "\u0625\u0644\u0649", "\u0644\u0627", "\u0647\u0630\u0627", "\u0623\u0648",
                        "\u0634\u0643\u0631\u0627", "\u062a\u0645\u0627\u0645", "\u0645\u0631\u062d\u0628\u0627", "\u0623\u0647\u0644\u0627", "\u0635\u0628\u0627\u062d", "\u0627\u0644\u062e\u064a\u0631", "\u0645\u0633\u0627\u0621", "\u0627\u0644\u0646\u0648\u0631",
                        "\u0627\u0644\u062d\u0645\u062f", "\u0644\u0644\u0647", "\u0625\u0646", "\u0634\u0627\u0621", "\u0633\u0639\u064a\u062f", "\u062d\u0632\u064a\u0646", "\u062d\u0628", "\u062d\u0628\u064a\u0628\u064a", "\u062a\u0633\u0644\u0645",
                        "\u0642\u062f\u0645", "\u0631\u062c\u0644", "\u0637\u0639\u0627\u0645", "\u0623\u0643\u0644", "\u0643\u0648\u0631\u0629", "\u0643\u0631\u0629", "\u062a\u0633\u062a", "\u0627\u062e\u062a\u0628\u0627\u0631", "\u0633\u062d\u0631"
                    ))
                }
                val existingArNorms = arList.map { normalizeArabic(it) }.toHashSet()
                for (bw in builtInArabicWords) {
                    if (!bw.contains(' ') && existingArNorms.add(normalizeArabic(bw))) {
                        arList.add(bw)
                    }
                }

                val tempArEntries = ArrayList<Entry>(arList.size)
                val tempArSet = HashSet<String>(arList.size)
                for (i in arList.indices) {
                    val w = arList[i]
                    val norm = normalizeArabic(w)
                    tempArEntries.add(Entry(norm, w, i))
                    tempArSet.add(norm)
                }
                val tempArFrequent = tempArEntries.take(min(tempArEntries.size, 5000)).toTypedArray()
                val tempArLetterMap = tempArEntries.groupBy { it.key.firstOrNull() ?: ' ' }

                tempArEntries.sortBy { it.key }
                val tempArKeys = Array(tempArEntries.size) { tempArEntries[it].key }
                val tempArWords = Array(tempArEntries.size) { tempArEntries[it].word }
                val tempArRanks = IntArray(tempArEntries.size) { tempArEntries[it].rank }
                val tempArArray = tempArEntries.toTypedArray()
                val tempArSymSpell = SymSpellIndex(tempArKeys, tempArWords, tempArRanks, maxIndexedWords = AR_SYMSPELL_MAX_INDEXED_WORDS)
                Log.d(TAG, "Dictionary load: Arabic ${tempArEntries.size} words + SymSpell (indexed $AR_SYMSPELL_MAX_INDEXED_WORDS) in ${(System.nanoTime() - loadStartNs) / 1_000_000}ms")

                // 3. Load Word-to-Emoji offline map
                val tempEmojiMap = mutableMapOf<String, List<String>>()
                try {
                    openAssetReader(appContext, "emoji_map.json")?.use { reader ->
                        val jsonStr = reader.readText()
                        val json = JSONObject(jsonStr)
                        val keys = json.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val arr = json.getJSONArray(k)
                            val list = ArrayList<String>(arr.length())
                            for (j in 0 until arr.length()) {
                                list.add(arr.getString(j))
                            }
                            tempEmojiMap[k] = list
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Using fallback emoji map", e)
                }

                if (tempEmojiMap.isEmpty()) {
                    tempEmojiMap["love"] = listOf("\u2764\ufe0f", "\uD83D\uDE0D", "\uD83D\uDC95", "\uD83E\uDD70")
                    tempEmojiMap["happy"] = listOf("\uD83D\uDE0A", "\uD83D\uDE03", "\uD83C\uDF89", "\uD83E\uDD73")
                    tempEmojiMap["sad"] = listOf("\uD83D\uDE22", "\uD83D\uDE2D", "\uD83D\uDE1E", "\uD83D\uDC94")
                    tempEmojiMap["fire"] = listOf("\uD83D\uDD25", "\u26a1", "\uD83D\uDCA5")
                    tempEmojiMap["magic"] = listOf("\uD83E\uDE84", "\uD83D\uDD2E", "\u2728", "\uD83C\uDFA9")
                    tempEmojiMap["test"] = listOf("\uD83E\uDDEA", "\uD83D\uDCDD", "\uD83D\uDD2C")
                    tempEmojiMap["foot"] = listOf("\uD83E\uDDB6", "\uD83D\uDC63", "\uD83D\uDC5F", "\u26bd")
                    tempEmojiMap["food"] = listOf("\uD83C\uDF55", "\uD83C\uDF54", "\uD83C\uDF5F", "\uD83C\uDF72")
                    tempEmojiMap["coffee"] = listOf("\u2615", "\uD83C\uDF75", "\uD83E\uDDCB")
                    tempEmojiMap["\u062d\u0628"] = listOf("\u2764\ufe0f", "\uD83D\uDE0D", "\uD83E\uDD70")
                    tempEmojiMap["\u0633\u0639\u064a\u062f"] = listOf("\uD83D\uDE03", "\uD83D\uDE0A", "\uD83C\uDF89")
                    tempEmojiMap["\u062d\u0632\u064a\u0646"] = listOf("\uD83D\uDE22", "\uD83D\uDE2D", "\uD83D\uDE1E")
                    tempEmojiMap["\u0634\u0643\u0631\u0627"] = listOf("\uD83D\uDE4F", "\uD83C\uDF39", "\u2764\ufe0f")
                }

                // 4. Load Next-Word transitions map
                val tempNextWordsMap = mutableMapOf<String, List<String>>()
                try {
                    openAssetReader(appContext, "next_words.json")?.use { reader ->
                        val jsonStr = reader.readText()
                        val json = JSONObject(jsonStr)
                        val keys = json.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val arr = json.getJSONArray(k)
                            val list = ArrayList<String>(arr.length())
                            for (j in 0 until arr.length()) {
                                list.add(arr.getString(j))
                            }
                            tempNextWordsMap[k] = list
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Using fallback next words map", e)
                }

                if (tempNextWordsMap.isEmpty()) {
                    tempNextWordsMap["let's"] = listOf("go", "do", "see", "meet", "try")
                    tempNextWordsMap["how"] = listOf("are", "is", "to", "do", "much")
                    tempNextWordsMap["what"] = listOf("is", "are", "do", "you", "time")
                    tempNextWordsMap["thank"] = listOf("you", "God", "everyone")
                    tempNextWordsMap["thanks"] = listOf("for", "a", "lot", "bro")
                    tempNextWordsMap["good"] = listOf("morning", "night", "job", "luck")
                    tempNextWordsMap["\u0635\u0628\u0627\u062d"] = listOf("\u0627\u0644\u062e\u064a\u0631", "\u0627\u0644\u0648\u0631\u062f", "\u0627\u0644\u0646\u0648\u0631")
                    tempNextWordsMap["\u0645\u0633\u0627\u0621"] = listOf("\u0627\u0644\u062e\u064a\u0631", "\u0627\u0644\u0646\u0648\u0631", "\u0627\u0644\u0648\u0631\u062f")
                    tempNextWordsMap["\u0634\u0643\u0631\u0627"] = listOf("\u062c\u0632\u064a\u0644\u0627", "\u0644\u0643", "\u064a\u0627")
                    tempNextWordsMap["\u0625\u0646"] = listOf("\u0634\u0627\u0621", "\u0627\u0644\u0644\u0647")
                    tempNextWordsMap["\u0627\u0644\u062d\u0645\u062f"] = listOf("\u0644\u0644\u0647")
                }

                enKeys = tempEnKeys
                enEntries = tempEnArray
                enFrequentEntries = tempEnFrequent
                enLetterMap = tempEnLetterMap
                enWordSet = tempEnSet
                enSymSpell = tempEnSymSpell
                arKeys = tempArKeys
                arEntries = tempArArray
                arFrequentEntries = tempArFrequent
                arLetterMap = tempArLetterMap
                arWordSet = tempArSet
                arSymSpell = tempArSymSpell
                emojiMap = tempEmojiMap
                nextWordsMap = tempNextWordsMap

                isLoaded = true
                isLoading = false
                Log.d(TAG, "Dictionary loaded: ${enEntries.size} English, ${arEntries.size} Arabic, ${emojiMap.size} emojis, ${nextWordsMap.size} bigrams in ${(System.nanoTime() - loadStartNs) / 1_000_000}ms total.")
            } catch (e: Exception) {
                Log.e(TAG, "Failed loading dictionary assets", e)
                isLoading = false
            }
        }
    }

    fun normalizeArabic(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '\u064B', '\u064C', '\u064D', '\u064E', '\u064F', '\u0650', '\u0651', '\u0652', '\u0670', '\u0640' -> continue
                '\u0623', '\u0625', '\u0622', '\u0671' -> sb.append('\u0627')
                '\u0629' -> sb.append('\u0647')
                '\u0649' -> sb.append('\u064a')
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    /**
     * Strictly verifies whether a word/token belongs to the requested keyboard language.
     * Prevents Arabic words from showing in English mode and English words from showing in Arabic mode.
     */
    fun isMatchingLanguage(text: String, isArabic: Boolean): Boolean {
        if (text.isBlank()) return false
        var hasArabic = false
        var hasLatin = false
        for (ch in text) {
            if (ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' || ch in '\u08A0'..'\u08FF' || ch in '\uFB50'..'\uFDFF' || ch in '\uFE70'..'\uFEFF') {
                hasArabic = true
            } else if ((ch in 'a'..'z') || (ch in 'A'..'Z')) {
                hasLatin = true
            }
        }
        return if (isArabic) {
            hasArabic && !hasLatin
        } else {
            hasLatin && !hasArabic
        }
    }

    /**
     * Checks if a word exists in the dictionary.
     */
    fun isKnownWord(word: String, isArabic: Boolean): Boolean {
        if (!isMatchingLanguage(word, isArabic)) return false
        val clean = if (isArabic) normalizeArabic(word) else word.trim().lowercase()
        if (clean.isEmpty()) return false
        val set = if (isArabic) arWordSet else enWordSet
        return set.contains(clean) ||
               (!isArabic && (contractionsMap.containsKey(clean) || contractionsMap.containsValue(clean))) ||
               UserHabitsManager.isLearnedWord(clean, isArabic)
    }

    /**
     * Finds related emojis for a given word offline using full semantic mappings and keyword matches.
     */
    fun getEmojisForWord(word: String, limit: Int = 4): List<String> {
        val clean = word.trim().lowercase()
        if (clean.isEmpty()) return emptyList()
        val norm = normalizeArabic(clean)

        val results = LinkedHashSet<String>()

        // 1. Direct emojiMap matches from ingested JSON
        emojiMap[clean]?.let { results.addAll(it) }
        emojiMap[norm]?.let { results.addAll(it) }

        // 2. High-precision semantic offline mapping (English & Arabic)
        val semanticMatches = lookupSemanticEmojis(clean, norm)
        results.addAll(semanticMatches)

        // 3. Keyword / prefix search in emojiMap for partial words (e.g., "foo" -> matches "food" -> \uD83C\uDF55, \uD83C\uDF54)
        if (results.size < limit && clean.length >= 3) {
            for ((k, list) in emojiMap) {
                if (k.startsWith(clean) || clean.startsWith(k)) {
                    results.addAll(list)
                    if (results.size >= limit * 2) break
                }
            }
        }

        return results.take(limit).toList()
    }

    private fun lookupSemanticEmojis(clean: String, norm: String): List<String> {
        return when {
            // Foot / Feet / Steps / Shoes
            clean in listOf("foot", "feet", "toe", "step", "walk", "walking", "runner", "shoe", "shoes") ->
                listOf("\uD83E\uDDB6", "\uD83D\uDC63", "\uD83D\uDC5F", "\uD83E\uDDE6")
            norm in listOf("\u0642\u062f\u0645", "\u0631\u062c\u0644", "\u062e\u0637\u0648\u0629", "\u0627\u0631\u062c\u0644", "\u0643\u0639\u0628", "\u062d\u0630\u0627\u0621", "\u0645\u0634\u0649", "\u064a\u0645\u0634\u064a") ->
                listOf("\uD83E\uDDB6", "\uD83D\uDC63", "\uD83D\uDC5F", "\uD83E\uDDE6")

            // Food / Eating / Snacks / Cooking
            clean in listOf("foo", "food", "eat", "eating", "eaten", "cook", "cooking", "snack", "dinner", "lunch", "meal", "pizza", "burger") ->
                listOf("\uD83C\uDF55", "\uD83C\uDF54", "\uD83C\uDF5F", "\uD83C\uDF72", "\uD83E\uDD57")
            norm in listOf("\u0637\u0639\u0627\u0645", "\u0627\u0643\u0644", "\u064a\u0627\u0643\u0644", "\u0648\u062c\u0628\u0629", "\u0628\u064a\u062a\u0632\u0627", "\u0628\u0631\u062c\u0631", "\u063a\u062f\u0627\u0621", "\u0639\u0634\u0627\u0621", "\u0637\u0628\u062e") ->
                listOf("\uD83C\uDF55", "\uD83C\uDF54", "\uD83C\uDF5F", "\uD83C\uDF72", "\uD83E\uDD57")

            // Football / Soccer / Sports
            clean in listOf("football", "soccer", "ball", "match", "game", "goal", "fifa") ->
                listOf("\u26bd", "\uD83C\uDFC8", "\uD83C\uDFDF\ufe0f", "\uD83C\uDFC6")
            norm in listOf("\u0643\u0648\u0631\u0629", "\u0643\u0631\u0629", "\u0642\u062f\u0645", "\u0645\u0628\u0627\u0631\u0627\u0629", "\u0645\u0644\u0639\u0628", "\u0647\u062f\u0641", "\u0643\u0627\u0633") ->
                listOf("\u26bd", "\uD83C\uDFDF\ufe0f", "\uD83C\uDFC6")

            // Sad / Crying / Tears / Heartbreak
            clean in listOf("sad", "sadness", "sadly", "cry", "crying", "tears", "depressed", "unhappy", "sorrow", "grief") ->
                listOf("\uD83D\uDE22", "\uD83D\uDE2D", "\uD83D\uDC94", "\uD83D\uDE1E", "\uD83E\uDD7A")
            norm in listOf("\u062d\u0632\u0646", "\u062d\u0632\u064a\u0646", "\u0632\u0639\u0644\u0627\u0646", "\u062f\u0645\u0648\u0639", "\u0628\u0643\u0649", "\u062a\u0639\u0628\u0627\u0646", "\u0645\u0642\u0647\u0648\u0631", "\u0642\u0644\u0628\u064a") ->
                listOf("\uD83D\uDE22", "\uD83D\uDE2D", "\uD83D\uDC94", "\uD83D\uDE1E", "\uD83E\uDD7A")

            // Happy / Joy / Smile / Laugh
            clean in listOf("happy", "happiness", "joy", "smile", "smiling", "glad", "cheerful", "excited") ->
                listOf("\uD83D\uDE0A", "\uD83D\uDE04", "\uD83D\uDE03", "\uD83C\uDF89", "\u2728")
            norm in listOf("\u0641\u0631\u062d", "\u0633\u0639\u064a\u062f", "\u0645\u0628\u0633\u0648\u0637", "\u0641\u0631\u062d\u0627\u0646", "\u0636\u062d\u0643", "\u0631\u0648\u0639\u0629", "\u0645\u0628\u062a\u0633\u0645") ->
                listOf("\uD83D\uDE03", "\uD83D\uDE0A", "\uD83C\uDF89", "\u2728")

            // Love / Heart / Romantic
            clean in listOf("love", "loving", "loved", "heart", "crush", "sweetheart", "kiss", "kisses", "romance") ->
                listOf("\u2764\ufe0f", "\uD83D\uDE0D", "\uD83E\uDD70", "\uD83D\uDC95", "\uD83D\uDC96", "\uD83D\uDE18")
            norm in listOf("\u062d\u0628", "\u0628\u062d\u0628\u0643", "\u0642\u0644\u0628\u064a", "\u062d\u0628\u064a\u0628\u064a", "\u062d\u0628\u064a\u0628\u062a\u064a", "\u0639\u0634\u0642\u064a", "\u063a\u0631\u0627\u0645", "\u0628\u0648\u0633\u0629") ->
                listOf("\u2764\ufe0f", "\uD83D\uDE0D", "\uD83E\uDD70", "\uD83D\uDC95", "\uD83D\uDE18")

            // Fire / Flame / Lit / Hot
            clean in listOf("fire", "flame", "lit", "hot", "burn", "burning", "spicy") ->
                listOf("\uD83D\uDD25", "\u26a1", "\uD83D\uDCA5")
            norm in listOf("\u0646\u0627\u0631", "\u0648\u0644\u0639\u0629", "\u062d\u0631\u064a\u0642\u0629", "\u0645\u0648\u0644\u0639", "\u0634\u0639\u0644\u0629") ->
                listOf("\uD83D\uDD25", "\u26a1", "\uD83D\uDCA5")

            // Test / Chemistry / Science / Quiz
            clean in listOf("test", "testing", "tested", "tests", "exam", "quiz", "check", "lab") ->
                listOf("\uD83E\uDDEA", "\uD83D\uDCDD", "\uD83D\uDD2C", "\u2705")
            norm in listOf("\u062a\u0633\u062a", "\u0627\u062e\u062a\u0628\u0627\u0631", "\u0627\u0645\u062a\u062d\u0627\u0646", "\u0641\u062d\u0635", "\u062a\u062c\u0631\u0628\u0629", "\u0645\u0639\u0645\u0644") ->
                listOf("\uD83E\uDDEA", "\uD83D\uDCDD", "\uD83D\uDD2C", "\u2705")

            // Thank / Thanks / Gratitude
            clean in listOf("thank", "thanks", "grateful", "appreciate", "blessed") ->
                listOf("\uD83D\uDE4F", "\uD83C\uDF39", "\u2764\ufe0f", "\u2728")
            norm in listOf("\u0634\u0643\u0631\u0627", "\u062a\u0633\u0644\u0645", "\u0645\u0634\u0643\u0648\u0631", "\u064a\u0633\u0644\u0645\u0648", "\u0627\u0644\u0641 \u0634\u0643\u0631", "\u0628\u0627\u0631\u0643 \u0627\u0644\u0644\u0647") ->
                listOf("\uD83D\uDE4F", "\uD83C\uDF39", "\u2764\ufe0f", "\u2728")

            // Good morning / Good night
            clean in listOf("morning", "sun", "sunrise") ->
                listOf("\u2600\ufe0f", "\uD83C\uDF05", "\u2615")
            clean in listOf("night", "sleep", "dream", "moon") ->
                listOf("\uD83C\uDF19", "\u2b50", "\uD83D\uDE34", "\u2728")
            norm in listOf("\u0635\u0628\u0627\u062d", "\u0634\u0645\u0633") ->
                listOf("\u2600\ufe0f", "\uD83C\uDF38", "\u2615")
            norm in listOf("\u0645\u0633\u0627\u0621", "\u0644\u064a\u0644", "\u0646\u0648\u0645", "\u0642\u0645\u0631") ->
                listOf("\uD83C\uDF19", "\u2728", "\uD83C\uDF39")

            // Money / Cash / Rich
            clean in listOf("money", "cash", "dollar", "rich", "wealth", "pay", "payment") ->
                listOf("\uD83D\uDCB0", "\uD83D\uDCB5", "\uD83E\uDD11", "\uD83D\uDCB3")
            norm in listOf("\u0641\u0644\u0648\u0633", "\u0645\u0635\u0627\u0631\u064a", "\u0645\u0627\u0644", "\u062f\u0648\u0644\u0627\u0631", "\u063a\u0646\u064a") ->
                listOf("\uD83D\uDCB0", "\uD83D\uDCB5", "\uD83E\uDD11")

            // Car / Driving / Vehicle
            clean in listOf("car", "drive", "driving", "auto", "vehicle", "ride") ->
                listOf("\uD83D\uDE97", "\uD83D\uDE98", "\uD83C\uDFCE\ufe0f")
            norm in listOf("\u0639\u0631\u0628\u064a\u0629", "\u0633\u064a\u0627\u0631\u0629", "\u0633\u0648\u0627\u0642\u0629", "\u0639\u0631\u0628\u064a\u0627\u062a") ->
                listOf("\uD83D\uDE97", "\uD83D\uDE98")

            // Coffee / Tea / Drinks
            clean in listOf("coffee", "tea", "drink", "cafe", "espresso", "latte", "cup") ->
                listOf("\u2615", "\uD83C\uDF75", "\uD83E\uDDCB", "\uD83E\uDD64")
            norm in listOf("\u0642\u0647\u0648\u0629", "\u0634\u0627\u064a", "\u0643\u0627\u0641\u064a\u0647", "\u0645\u0634\u0631\u0648\u0628", "\u0639\u0635\u064a\u0631") ->
                listOf("\u2615", "\uD83C\uDF75", "\uD83E\uDDCB")

            // Party / Celebration / Birthday
            clean in listOf("party", "celebrate", "birthday", "cheers", "festival", "dance") ->
                listOf("\uD83C\uDF89", "\uD83E\uDD73", "\uD83C\uDF7E", "\uD83C\uDF82", "\uD83C\uDF88")
            norm in listOf("\u062d\u0641\u0644\u0629", "\u0639\u064a\u062f \u0645\u064a\u0644\u0627\u062f", "\u0645\u0628\u0631\u0648\u0643", "\u062a\u0647\u0627\u0646\u064a\u0646\u0627", "\u0627\u062d\u062a\u0641\u0627\u0644") ->
                listOf("\uD83C\uDF89", "\uD83E\uDD73", "\uD83C\uDF82", "\uD83C\uDF88")

            // Magic / Mystery / Trick
            clean in listOf("magic", "magical", "trick", "wizard", "illusion", "secret") ->
                listOf("\uD83E\uDE84", "\uD83D\uDD2E", "\u2728", "\uD83C\uDFA9", "\uD83E\uDD2B")
            norm in listOf("\u0633\u062d\u0631", "\u062e\u062f\u0639\u0629", "\u0633\u0627\u062d\u0631", "\u0633\u0631\u064a", "\u062e\u0641\u064a") ->
                listOf("\uD83E\uDE84", "\uD83D\uDD2E", "\u2728", "\uD83C\uDFA9", "\uD83E\uDD2B")

            // Affirmation / OK / Yes / Done
            clean in listOf("ok", "okay", "yes", "done", "good", "great", "nice", "perfect", "cool") ->
                listOf("\uD83D\uDC4D", "\uD83D\uDC4C", "\u2705", "\uD83D\uDE0E", "\uD83D\uDCAF")
            norm in listOf("\u062a\u0645\u0627\u0645", "\u0635\u062d", "\u0645\u0627\u0634\u064a", "\u0627\u0648\u0643\u064a", "\u0645\u0636\u0628\u0648\u0637", "\u062d\u0644\u0648", "\u062c\u0645\u064a\u0644") ->
                listOf("\uD83D\uDC4D", "\uD83D\uDC4C", "\u2705", "\uD83D\uDCAF")

            // Laugh / LOL / Funny
            clean in listOf("lol", "haha", "hahaha", "laugh", "funny", "hilarious", "joke") ->
                listOf("\uD83D\uDE02", "\uD83E\uDD23", "\uD83D\uDE06")
            norm in listOf("\u0647\u0647\u0647\u0647", "\u0647\u0647\u0647\u0647\u0647", "\u0636\u062d\u0643", "\u0646\u0643\u062a\u0647", "\u0645\u0633\u062e\u0631\u0629") ->
                listOf("\uD83D\uDE02", "\uD83E\uDD23", "\uD83D\uDE06")

            else -> emptyList()
        }
    }

    /**
     * Morphological generator: derives past tense, progressive (-ing), plural/3rd-person (-s/-es),
     * and agent nouns for English and derivations for Arabic.
     */
    fun getMorphologicalForms(word: String, isArabic: Boolean): List<String> {
        val clean = word.trim().lowercase()
        if (clean.length < 2) return emptyList()

        val results = LinkedHashSet<String>()

        if (isArabic) {
            val norm = normalizeArabic(clean)
            val direct = arabicMorphologyMap[norm] ?: arabicMorphologyMap[clean]
            if (direct != null) {
                results.addAll(direct)
            }
            // Area 4: the blind يـ / ـت / سـ / الـ fallback prefixes are
            // DELETED. Inflected forms now live explicitly in dict_ar.txt
            // (يكتب / تكتب / نكتب / كتبت / كتبوا / الكتاب / كتابة); the
            // fallback almost never fired anyway, because its output had
            // to be in the dictionary to survive, and when it did fire it
            // could invent forms. The 25-entry arabicMorphologyMap above
            // is kept unchanged.
        } else {
            val irregular = irregularEnglishForms[clean]
            if (irregular != null) {
                results.addAll(irregular)
            }

            when {
                clean.endsWith("e") -> {
                    results.add(clean + "d")
                    results.add(clean + "r")
                    results.add(clean.dropLast(1) + "ing")
                    results.add(clean + "s")
                }
                clean.endsWith("y") && clean.length > 2 && !isVowel(clean[clean.length - 2]) -> {
                    val stem = clean.dropLast(1)
                    results.add(stem + "ied")
                    results.add(stem + "ies")
                    results.add(clean + "ing")
                }
                clean.endsWith("s") || clean.endsWith("sh") || clean.endsWith("ch") || clean.endsWith("x") || clean.endsWith("z") -> {
                    results.add(clean + "es")
                    results.add(clean + "ed")
                    results.add(clean + "ing")
                }
                shouldDoubleConsonant(clean) -> {
                    val last = clean.last()
                    results.add(clean + last + "ed")
                    results.add(clean + last + "ing")
                    results.add(clean + last + "er")
                    results.add(clean + "s")
                }
                else -> {
                    results.add(clean + "ing")
                    results.add(clean + "ed")
                    results.add(clean + "s")
                    results.add(clean + "er")
                }
            }
        }

        return results.filter { it != clean && it.isNotEmpty() }
    }

    private fun isVowel(c: Char): Boolean = c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u'

    private fun shouldDoubleConsonant(w: String): Boolean {
        if (w.length in 3..5) {
            val last = w[w.length - 1]
            val secondLast = w[w.length - 2]
            val thirdLast = w[w.length - 3]
            if (!isVowel(last) && last != 'w' && last != 'x' && last != 'y' && isVowel(secondLast) && !isVowel(thirdLast)) {
                return true
            }
        }
        return false
    }

    // Built-in next-word predictions (Bigrams and Multi-Word Trigrams / Phrases)
    private val builtInNextWords = mapOf(
        // Multi-word trigram / 4-gram heads
        "i am going" to listOf("to", "home", "there", "out", "back"),
        "am going" to listOf("to", "home", "there", "out", "back", "in"),
        "can you please" to listOf("help", "send", "check", "call", "let", "give"),
        "you please" to listOf("help", "send", "check", "call", "let", "give"),
        "how are you" to listOf("doing", "today", "feeling"),
        "are you" to listOf("ready", "sure", "okay", "going", "there", "doing", "free"),
        "good morning" to listOf("everyone", "to", "all", "how", "have"),
        "good night" to listOf("and", "sleep", "sweet", "everyone"),
        "thank you for" to listOf("the", "your", "everything", "all", "being"),
        "thank you so" to listOf("much"),
        "thank you" to listOf("so", "very", "for", "all"),
        "let me know" to listOf("if", "when", "what", "how"),
        "me know" to listOf("if", "when", "what", "how"),
        "i want to" to listOf("know", "see", "go", "be", "do", "get", "thank", "tell"),
        "want to" to listOf("know", "see", "go", "be", "do", "get", "thank"),
        "looking forward to" to listOf("seeing", "hearing", "meeting", "working"),
        "forward to" to listOf("seeing", "hearing", "meeting", "working"),
        "one of the" to listOf("best", "most", "biggest", "first", "main"),
        "of the" to listOf("best", "most", "day", "world", "year", "time"),
        "as soon as" to listOf("possible", "you", "we", "I"),
        "have a good" to listOf("day", "time", "night", "weekend", "one"),
        "a good" to listOf("day", "time", "idea", "friend", "job", "one"),
        "nice to meet" to listOf("you"),
        "to meet" to listOf("you"),
        "what do you" to listOf("think", "mean", "want", "do", "say"),
        "do you think" to listOf("that", "it", "so", "we", "you"),
        "do you" to listOf("know", "want", "have", "think", "need", "like", "see"),
        "i will be" to listOf("there", "back", "happy", "able"),
        "will be" to listOf("there", "back", "happy", "able", "great"),
        "it is a" to listOf("good", "great", "very", "nice", "pleasure"),
        "is a" to listOf("good", "great", "very", "little", "big", "new"),
        "would like to" to listOf("thank", "know", "see", "say", "invite"),
        "i would like" to listOf("to", "a"),
        "give me a" to listOf("call", "minute", "hand", "chance", "break"),

        // Arabic multi-word trigrams
        "\u0627\u0644\u0633\u0644\u0627\u0645 \u0639\u0644\u064a\u0643\u0645" to listOf("\u0648\u0631\u062d\u0645\u0629", "\u0648\u0631\u062d\u0645\u0629 \u0627\u0644\u0644\u0647", "\u064a\u0627"),
        "\u0648\u0631\u062d\u0645\u0629 \u0627\u0644\u0644\u0647" to listOf("\u0648\u0628\u0631\u0643\u0627\u062a\u0647"),
        "\u0625\u0646 \u0634\u0627\u0621 \u0627\u0644\u0644\u0647" to listOf("\u062e\u064a\u0631", "\u062a\u0645\u0627\u0645", "\u062a\u0643\u0648\u0646", "\u0623\u0634\u0648\u0641\u0643", "\u0642\u0631\u064a\u0628\u0627"),
        "\u0627\u0646 \u0634\u0627\u0621 \u0627\u0644\u0644\u0647" to listOf("\u062e\u064a\u0631", "\u062a\u0645\u0627\u0645", "\u062a\u0643\u0648\u0646", "\u0623\u0634\u0648\u0641\u0643", "\u0642\u0631\u064a\u0628\u0627"),
        "\u0634\u0627\u0621 \u0627\u0644\u0644\u0647" to listOf("\u062e\u064a\u0631", "\u062a\u0645\u0627\u0645", "\u062a\u0643\u0648\u0646", "\u0623\u0634\u0648\u0641\u0643"),
        "\u0627\u0644\u062d\u0645\u062f \u0644\u0644\u0647" to listOf("\u0639\u0644\u0649", "\u062f\u0627\u0626\u0645\u0627", "\u0643\u062b\u064a\u0631\u0627", "\u0631\u0628", "\u062a\u0645\u0627\u0645"),
        "\u0635\u0628\u0627\u062d \u0627\u0644\u062e\u064a\u0631" to listOf("\u064a\u0627", "\u0639\u0644\u064a\u0643", "\u062d\u0628\u064a\u0628\u064a", "\u064a\u0627 \u063a\u0627\u0644\u064a"),
        "\u0645\u0633\u0627\u0621 \u0627\u0644\u062e\u064a\u0631" to listOf("\u064a\u0627", "\u0639\u0644\u064a\u0643", "\u062d\u0628\u064a\u0628\u064a"),
        "\u0643\u0644 \u0633\u0646\u0629 \u0648\u0627\u0646\u062a" to listOf("\u0637\u064a\u0628", "\u0628\u062e\u064a\u0631", "\u0633\u0627\u0644\u0645"),
        "\u0633\u0646\u0629 \u0648\u0627\u0646\u062a" to listOf("\u0637\u064a\u0628", "\u0628\u062e\u064a\u0631"),
        "\u0643\u0644 \u0639\u0627\u0645 \u0648\u0627\u0646\u062a\u0645" to listOf("\u0628\u062e\u064a\u0631", "\u0628\u0635\u062d\u0629"),
        "\u0639\u0627\u0645 \u0648\u0627\u0646\u062a\u0645" to listOf("\u0628\u062e\u064a\u0631"),
        "\u062c\u0632\u0627\u0643 \u0627\u0644\u0644\u0647" to listOf("\u062e\u064a\u0631\u0627", "\u0643\u0644", "\u0623\u0644\u0641"),
        "\u0634\u0643\u0631\u0627 \u062c\u0632\u064a\u0644\u0627" to listOf("\u0644\u0643", "\u064a\u0627", "\u0639\u0644\u0649", "\u0623\u062e\u064a"),
        "\u0645\u0646 \u0641\u0636\u0644\u0643" to listOf("\u0645\u0645\u0643\u0646", "\u0639\u0627\u064a\u0632", "\u0644\u0648", "\u0623\u062d\u062a\u0627\u062c"),
        "\u0639\u0627\u0645\u0644 \u0627\u064a\u0647" to listOf("\u064a\u0627", "\u0627\u0644\u0646\u0647\u0627\u0631\u062f\u0629", "\u0641\u064a", "\u0623\u062e\u0628\u0627\u0631\u0643", "\u062f\u0644\u0648\u0642\u062a\u064a"),
        "\u0623\u0644\u0641 \u0645\u0628\u0631\u0648\u0643" to listOf("\u064a\u0627", "\u062d\u0628\u064a\u0628\u064a", "\u0639\u0644\u064a\u0643"),
        "\u0648\u062d\u0634\u062a\u0646\u064a \u062c\u062f\u0627" to listOf("\u064a\u0627", "\u0648\u0627\u0644\u0644\u0647"),
        "\u0628\u062d\u0628\u0643 \u062c\u062f\u0627" to listOf("\u064a\u0627", "\u0648\u0631\u0628\u0646\u0627"),

        // Standard Bigrams
        "foot" to listOf("ball", "prints", "step", "wear", "and", "it", "traffic", "note"),
        "feet" to listOf("tall", "away", "above", "below", "long", "wide", "and", "off", "high"),
        "food" to listOf("and", "is", "delivery", "store", "court", "truck", "safety"),
        "football" to listOf("game", "match", "player", "club", "team", "season"),
        "test" to listOf("results", "flight", "case", "drive", "tube", "run", "it", "out"),
        "testing" to listOf("and", "the", "is", "phase", "process", "framework", "new", "methods"),
        "let" to listOf("us", "me", "go", "it", "know", "them", "him", "her"),
        "let's" to listOf("go", "do", "see", "meet", "talk", "start", "get", "try", "make"),
        "sad" to listOf("to", "that", "and", "about", "day", "news", "story"),
        "happy" to listOf("birthday", "new", "to", "for", "day", "anniversary", "with"),
        "love" to listOf("you", "it", "this", "my", "to", "so", "forever"),
        "thank" to listOf("you", "God", "so", "very", "everyone", "him", "her"),
        "thanks" to listOf("for", "a", "lot", "again", "bro", "so", "much", "man"),
        "how" to listOf("are", "is", "about", "to", "do", "can", "was", "did"),
        "what" to listOf("is", "are", "do", "about", "did", "happened", "time", "can"),
        "where" to listOf("are", "is", "do", "did", "were", "can"),
        "who" to listOf("is", "are", "was", "were", "knows", "can"),
        "why" to listOf("not", "did", "do", "is", "are", "would"),
        "i" to listOf("am", "have", "will", "would", "want", "think", "love", "can", "know", "need", "feel"),
        "you" to listOf("are", "have", "can", "will", "want", "know", "think", "need", "look"),
        "he" to listOf("is", "was", "has", "said", "will", "wants", "can"),
        "she" to listOf("is", "was", "has", "said", "will", "wants", "can"),
        "we" to listOf("are", "have", "can", "will", "need", "want", "should"),
        "they" to listOf("are", "were", "have", "will", "can", "said"),
        "it" to listOf("is", "was", "will", "would", "has", "can", "looks", "seems"),
        "good" to listOf("morning", "night", "job", "luck", "idea", "day", "news", "time", "one", "thing"),
        "great" to listOf("job", "work", "idea", "news", "day", "time", "to"),
        "see" to listOf("you", "it", "what", "how", "if", "that"),
        "have" to listOf("a", "been", "to", "you", "fun", "time", "done"),
        "can" to listOf("you", "I", "we", "be", "do", "see", "help"),
        "will" to listOf("be", "have", "do", "see", "call", "come"),
        "do" to listOf("you", "not", "it", "that", "this"),
        "my" to listOf("friend", "love", "phone", "car", "name", "life", "dear"),
        "your" to listOf("name", "phone", "time", "help", "order", "place"),
        "fire" to listOf("alarm", "department", "truck", "station", "hazard"),
        "please" to listOf("help", "send", "check", "call", "let", "give", "tell"),
        "i'm" to listOf("sorry", "good", "going", "sure", "happy", "not", "on", "here"),
        "don't" to listOf("know", "worry", "think", "want", "have", "forget", "be"),
        "can't" to listOf("wait", "believe", "do", "find", "see", "help"),
        "won't" to listOf("be", "take", "have", "do", "work"),
        "there" to listOf("is", "are", "was", "were", "will"),
        "when" to listOf("you", "we", "i", "it", "are", "did"),
        "no" to listOf("problem", "worries", "way", "one", "thank", "more"),
        "talk" to listOf("to", "soon", "later", "about"),
        "on" to listOf("the", "my", "time", "your", "this"),
        "in" to listOf("the", "a", "my", "this", "time"),
        "to" to listOf("the", "be", "do", "see", "you", "go", "get"),
        "for" to listOf("the", "you", "me", "a", "sure", "this"),

        // Arabic Bigrams
        "\u0627\u0644\u0633\u0644\u0627\u0645" to listOf("\u0639\u0644\u064a\u0643\u0645", "\u0648\u0631\u062d\u0645\u0629", "\u0648\u0627\u0644\u0623\u0645\u0627\u0646"),
        "\u0635\u0628\u0627\u062d" to listOf("\u0627\u0644\u062e\u064a\u0631", "\u0627\u0644\u0648\u0631\u062f", "\u0627\u0644\u0646\u0648\u0631", "\u0627\u0644\u0641\u0644", "\u0627\u0644\u062c\u0645\u0627\u0644"),
        "\u0645\u0633\u0627\u0621" to listOf("\u0627\u0644\u062e\u064a\u0631", "\u0627\u0644\u0646\u0648\u0631", "\u0627\u0644\u0648\u0631\u062f", "\u0627\u0644\u0641\u0644", "\u0627\u0644\u062c\u0645\u0627\u0644"),
        "\u0634\u0643\u0631\u0627" to listOf("\u062c\u0632\u064a\u0644\u0627", "\u0644\u0643", "\u064a\u0627", "\u062c\u062f\u0627", "\u0643\u062a\u064a\u0631", "\u062d\u0628\u064a\u0628\u064a", "\u0639\u0644\u064a\u0643", "\u0623\u0648\u064a", "\u0644\u064a\u0643"),
        "\u0627\u0644\u062d\u0645\u062f" to listOf("\u0644\u0644\u0647", "\u0648\u0627\u0644\u0634\u0643\u0631 \u0644\u0644\u0647", "\u062d\u0645\u062f\u0627", "\u0648\u0627\u0644\u0634\u0643\u0631", "\u062f\u0627\u0626\u0645\u0627"),
        "\u0627\u0646" to listOf("\u0634\u0627\u0621", "\u0634\u0627\u0621 \u0627\u0644\u0644\u0647", "\u0643\u0646\u062a", "\u0644\u0645", "\u0643\u0627\u0646"),
        "\u0625\u0646" to listOf("\u0634\u0627\u0621", "\u0634\u0627\u0621 \u0627\u0644\u0644\u0647", "\u0643\u0646\u062a", "\u0644\u0645", "\u0643\u0627\u0646"),
        "\u0639\u0627\u0645\u0644" to listOf("\u0627\u064a\u0647", "\u0627\u064a", "\u062a\u0645\u0627\u0645", "\u0634\u063a\u0644", "\u062d\u0633\u0627\u0628\u0643", "\u0646\u0641\u0633\u0643"),
        "\u0627\u0632\u064a\u0643" to listOf("\u064a\u0627", "\u0639\u0627\u0645\u0644 \u0627\u064a\u0647", "\u0627\u062e\u0628\u0627\u0631\u0643", "\u0639\u0627\u0645\u0644"),
        "\u062a\u0645\u0627\u0645" to listOf("\u062c\u062f\u0627", "\u0627\u0644\u062d\u0645\u062f \u0644\u0644\u0647", "\u064a\u0627 \u0628\u0627\u0634\u0627", "\u0643\u062f\u0647", "\u064a\u0627", "\u0627\u0644\u062d\u0645\u062f"),
        "\u0627\u0646\u0627" to listOf("\u062a\u0645\u0627\u0645", "\u0628\u062e\u064a\u0631", "\u0641\u064a", "\u0631\u0627\u064a\u062d", "\u0628\u062d\u0628\u0643", "\u0639\u0627\u064a\u0632", "\u0645\u0634", "\u062c\u0627\u064a", "\u0643\u0646\u062a"),
        "\u0627\u0646\u062a" to listOf("\u0641\u064a\u0646", "\u0639\u0627\u0645\u0644 \u0627\u064a\u0647", "\u0648\u062d\u0634\u0646\u064a", "\u0635\u062d", "\u062c\u0645\u064a\u0644"),
        "\u0647\u0648" to listOf("\u0641\u064a\u0646", "\u0643\u0627\u0646", "\u0642\u0627\u0644", "\u0631\u0627\u064a\u062d"),
        "\u0647\u064a" to listOf("\u0641\u064a\u0646", "\u0643\u0627\u0646\u062a", "\u0642\u0627\u0644\u062a", "\u0631\u0627\u064a\u062d\u0629"),
        "\u0643\u0644" to listOf("\u0633\u0646\u0629", "\u0639\u0627\u0645", "\u064a\u0648\u0645", "\u062d\u0627\u062c\u0629", "\u0645\u0631\u0629", "\u0648\u0627\u062d\u062f", "\u0634\u064a\u0621", "\u0627\u0644\u0646\u0627\u0633"),
        "\u0641\u064a" to listOf("\u0627\u0644\u0628\u064a\u062a", "\u0627\u0644\u0634\u063a\u0644", "\u0627\u0644\u0637\u0631\u064a\u0642", "\u0645\u0635\u0631", "\u0643\u0644 \u0645\u0643\u0627\u0646", "\u0627\u0644\u0639\u0645\u0644", "\u0643\u0644", "\u0627\u0644\u0648\u0642\u062a", "\u0627\u0646\u062a\u0638\u0627\u0631\u0643", "\u0627\u0644\u0645\u062f\u0631\u0633\u0629", "\u0627\u0644\u0642\u0627\u0647\u0631\u0629"),
        "\u0645\u0639" to listOf("\u0627\u0644\u0633\u0644\u0627\u0645\u0629", "\u0623\u0644\u0641 \u0633\u0644\u0627\u0645\u0629", "\u0628\u0639\u0636", "\u062d\u0628\u064a\u0628\u064a", "\u0627\u0644\u0648\u0642\u062a"),
        "\u0645\u0646" to listOf("\u0641\u0636\u0644\u0643", "\u063a\u064a\u0631", "\u0627\u0644\u0644\u0647", "\u0642\u0628\u0644", "\u062c\u062f\u064a\u062f"),
        "\u0628\u0627\u0631\u0643" to listOf("\u0627\u0644\u0644\u0647", "\u0641\u064a\u0643", "\u0644\u0643"),
        "\u062c\u0632\u0627\u0643" to listOf("\u0627\u0644\u0644\u0647", "\u062e\u064a\u0631\u0627"),
        "\u0645\u0639\u0644\u0634" to listOf("\u064a\u0627", "\u062d\u0628\u064a\u0628\u064a", "\u0648\u0627\u0644\u0644\u0647"),
        "\u064a\u0627" to listOf("\u0631\u0628", "\u062d\u0628\u064a\u0628\u064a", "\u0623\u062e\u064a", "\u063a\u0627\u0644\u064a", "\u0633\u0644\u0627\u0645"),
        "\u0643\u064a\u0641" to listOf("\u062d\u0627\u0644\u0643", "\u0627\u0644\u062d\u0627\u0644", "\u0623\u0645\u0648\u0631\u0643"),
        "\u0645\u0627\u0634\u064a" to listOf("\u062a\u0645\u0627\u0645", "\u064a\u0627", "\u062d\u0628\u064a\u0628\u064a", "\u062e\u0644\u0627\u0635"),
        "\u062a\u0633\u0628\u062d" to listOf("\u0639\u0644\u0649", "\u0628\u062e\u064a\u0631"),
        "\u062a\u0635\u0628\u062d" to listOf("\u0639\u0644\u0649", "\u0628\u062e\u064a\u0631", "\u0639\u0644\u0649 \u062e\u064a\u0631"),

        // Area 4 (2026-12-01): everyday Arabic bigrams from
        // ARABIC_EXPANSION_DRAFT.md §3 (39 new keys) + the same set in
        // next_words.json. Written in literal Arabic (file is UTF-8);
        // the older entries above use \u escapes for the same words.
        // Draft key "أنا" is NOT added separately: lookups normalise
        // أنا -> انا, so it is covered by the extended "انا" entry above.
        "أنا عايز" to listOf("أروح", "أكل", "أشرب", "أنام"),
        "وحشتني" to listOf("جدا"),
        "بحبك" to listOf("جدا", "أوي"),
        "لو سمحت" to listOf("ممكن", "عايز"),
        "ممكن" to listOf("أروح", "أكل", "أشرب", "أسأل"),
        "عايز" to listOf("أروح", "أكل", "أشرب", "أنام", "أتكلم"),
        "أنا رايح" to listOf("البيت", "الشغل", "المدرسة", "السوق"),
        "أنا في" to listOf("البيت", "الشغل", "المدرسة", "الطريق"),
        "على" to listOf("خير", "فكرة", "كل", "حساب", "طول", "الموعد", "العموم"),
        "بعد" to listOf("كده", "شوية", "الظهر", "المغرب"),
        "قبل" to listOf("كده", "ما", "الظهر"),
        "دلوقتي" to listOf("حالا", "مش", "فاضي"),
        "النهارده" to listOf("الصبح", "بالليل", "الجو"),
        "بكره" to listOf("الصبح", "إن شاء الله"),
        "امتى" to listOf("هتيجي", "هنروح", "هنبدأ"),
        "ليه" to listOf("كده", "مش", "انت"),
        "كده" to listOf("كويس", "تمام", "أحسن"),
        "يعني" to listOf("ايه", "كده", "مش"),
        "عشان" to listOf("كده", "خاطرك"),
        "كتير" to listOf("أوي", "جدا", "قوي"),
        "جدا" to listOf("حلو", "جميل", "كويس"),
        "حلو" to listOf("أوي", "جدا", "قوي"),
        "جميل" to listOf("أوي", "جدا"),
        "يلا" to listOf("بينا", "نروح", "نبدأ"),
        "خلاص" to listOf("كده", "يا", "تمام"),
        "بس" to listOf("كده", "شوية"),
        "فين" to listOf("البيت", "الشغل", "المدرسة"),
        "منين" to listOf("انت", "جاي", "دي"),
        "ايه" to listOf("ده", "دي", "الأخبار", "رأيك"),
        "ازاي" to listOf("حالك", "كده", "عملت"),
        "إلى" to listOf("اللقاء", "البيت", "الشغل"),
        "الله" to listOf("يخليك", "يبارك", "أكبر", "أعلم"),
        "يا رب" to listOf("يكون", "يسهل", "يوفقك"),
        "إن شاء" to listOf("الله"),
        "ما شاء" to listOf("الله"),
        "لا إله" to listOf("إلا الله"),
        "رمضان" to listOf("كريم", "مبارك"),
        "عيد" to listOf("سعيد", "مبارك", "الفطر", "الأضحى"),
        "ألف" to listOf("مبروك", "شكر"),
    )

    /**
     * Keyboard-aware distance & proximity evaluator delegating to SpatialDecoder.
     */
    object KeyboardDistance {
        fun substitutionCost(c1: Char, c2: Char, isArabic: Boolean): Float {
            return SpatialDecoder.substitutionCost(c1, c2, isArabic, touchPoint = null)
        }

        fun distance(s1: String, s2: String, isArabic: Boolean): Float {
            return SpatialDecoder.spatialDistance(s1, s2, isArabic, touchPoints = emptyList())
        }
    }

    private fun buildFallbackSymSpell(isArabic: Boolean): SymSpellIndex {
        val coreWords = if (isArabic) {
            (builtInArabicWords + listOf(
                "\u0627\u0644\u0644\u0647", "\u0641\u064a", "\u0645\u0646", "\u0639\u0644\u0649", "\u0625\u0644\u0649", "\u0647\u0630\u0627", "\u0623\u0646\u0627", "\u0623\u0646\u062a", "\u0645\u0639", "\u0643\u0644",
                "\u0627\u0644\u062e\u064a\u0631", "\u0627\u0644\u0646\u0648\u0631", "\u0634\u0627\u0621", "\u0639\u0644\u064a\u0643\u0645", "\u0639\u0627\u0645\u0644", "\u0627\u064a\u0647", "\u062c\u062f\u0627", "\u062c\u0632\u064a\u0644\u0627", "\u062d\u0628\u064a\u0628\u064a", "\u0628\u062e\u064a\u0631"
            )).filter { !it.contains(' ') }
        } else {
            (listOf(
                "the", "be", "to", "of", "and", "a", "in", "that", "have", "i", "it", "for", "not", "on", "with",
                "he", "as", "you", "do", "at", "this", "but", "his", "by", "from", "they", "we", "say", "her", "she",
                "am", "are", "is", "was", "were", "will", "can", "go", "going", "know", "how", "what", "when", "where",
                "why", "who", "all", "one", "lot", "morning", "night", "day", "word", "work", "hand", "friend", "hello"
            ) + builtInEnglishWords + commonTypoOverrides.values.flatten().filter { !it.contains(' ') })
        }

        val entries = ArrayList<Entry>(coreWords.size)
        val seen = HashSet<String>()
        coreWords.forEachIndexed { idx, w ->
            val key = if (isArabic) normalizeArabic(w) else w.lowercase()
            if (key.isNotEmpty() && seen.add(key)) {
                entries.add(Entry(key, w, idx * 5))
            }
        }
        entries.sortBy { it.key }
        return SymSpellIndex(
            keys = Array(entries.size) { entries[it].key },
            words = Array(entries.size) { entries[it].word },
            ranks = IntArray(entries.size) { entries[it].rank },
            maxIndexedWords = entries.size
        )
    }

    @Volatile
    private var fallbackEnSymSpell: SymSpellIndex? = null
    @Volatile
    private var fallbackArSymSpell: SymSpellIndex? = null

    private fun getSymSpell(isArabic: Boolean): SymSpellIndex {
        return if (isArabic) {
            arSymSpell ?: fallbackArSymSpell ?: buildFallbackSymSpell(true).also { fallbackArSymSpell = it }
        } else {
            enSymSpell ?: fallbackEnSymSpell ?: buildFallbackSymSpell(false).also { fallbackEnSymSpell = it }
        }
    }

    private fun assetNextWordPosition(prevWord: String, prevPrevWord: String, candidateKey: String, isArabic: Boolean): Int {
        if (prevWord.isEmpty()) return -1
        val norm1 = if (isArabic) normalizeArabic(prevWord) else prevWord
        if (prevPrevWord.isNotEmpty()) {
            val phrase2 = "$prevPrevWord $prevWord"
            val norm2 = if (isArabic) normalizeArabic(phrase2) else phrase2
            val pTri = builtInNextWords[phrase2]?.indexOfFirst { it.equals(candidateKey, ignoreCase = true) } ?: -1
            if (pTri >= 0) return pTri
            val pTriNorm = nextWordsMap[norm2]?.indexOfFirst { it.equals(candidateKey, ignoreCase = true) } ?: -1
            if (pTriNorm >= 0) return pTriNorm
        }
        val pBi = builtInNextWords[prevWord]?.indexOfFirst { it.equals(candidateKey, ignoreCase = true) }
            ?: builtInNextWords[norm1]?.indexOfFirst { it.equals(candidateKey, ignoreCase = true) }
            ?: -1
        if (pBi >= 0) return pBi
        return nextWordsMap[prevWord]?.indexOfFirst { it.equals(candidateKey, ignoreCase = true) }
            ?: nextWordsMap[norm1]?.indexOfFirst { it.equals(candidateKey, ignoreCase = true) }
            ?: -1
    }

    private fun bigramScoreBetween(leftKey: String, rightKey: String, isArabic: Boolean): Float {
        var score = 0f
        val userBi = UserHabitsManager.getBigramScore(leftKey, rightKey)
        if (userBi > 0) score += 1600f + ln((userBi + 1).toDouble()).toFloat() * 800f
        val pos = assetNextWordPosition(leftKey, "", rightKey, isArabic)
        if (pos >= 0) score += (12 - pos).coerceAtLeast(2) * 260f
        return score
    }

    /**
     * Next-word prediction utilizing the last 2-3 words weighted by corpus probability,
     * positional transition rank, and UserHabitsManager personal trigrams/bigrams.
     */
    fun getNextWords(previousWords: List<String>, isArabic: Boolean, limit: Int = 8): List<String> {
        val words = previousWords.map { it.trim() }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()

        val candidateScores = LinkedHashMap<String, Float>()
        val symSpell = getSymSpell(isArabic)

        fun addCandidate(word: String, baseScore: Float) {
            if (!isMatchingLanguage(word, isArabic)) return
            val key = if (isArabic) normalizeArabic(word) else word.lowercase()
            val rank = symSpell.getBestRank(key) ?: 20000
            val priorBoost = SpatialDecoder.corpusPriorScore(rank) * 0.12f
            val total = baseScore + priorBoost
            val existing = candidateScores[word]
            if (existing == null || total > existing) {
                candidateScores[word] = total
            }
        }

        val p1 = words.getOrNull(0)?.lowercase() ?: ""
        val p2 = words.getOrNull(1)?.lowercase() ?: ""
        val p3 = words.getOrNull(2)?.lowercase() ?: ""

        // 1. User Habits learned trigrams and bigrams
        val userLearned = UserHabitsManager.getLearnedNextWords(p1, p2, isArabic, limit = 8)
        userLearned.forEachIndexed { idx, w ->
            val tri = if (p2.isNotEmpty()) UserHabitsManager.getTrigramScore(p2, p1, w) else 0
            val bi = UserHabitsManager.getBigramScore(p1, w)
            val bonus = 9000f + (tri * 1400f) + (bi * 700f) - (idx * 120f)
            addCandidate(w, bonus)
        }

        // 2. 3-word phrase context (e.g. "i am going" -> "to", "home", "there")
        if (p3.isNotEmpty() && p2.isNotEmpty() && p1.isNotEmpty()) {
            val phrase3 = "$p3 $p2 $p1"
            val norm3 = if (isArabic) normalizeArabic(phrase3) else phrase3
            listOfNotNull(builtInNextWords[phrase3], builtInNextWords[norm3], nextWordsMap[phrase3], nextWordsMap[norm3])
                .forEach { list ->
                    list.forEachIndexed { idx, w ->
                        addCandidate(w, 7200f - (idx * 220f))
                    }
                }
        }

        // 3. 2-word phrase context (e.g. "am going" -> "to", "good morning" -> "everyone")
        if (p2.isNotEmpty() && p1.isNotEmpty()) {
            val phrase2 = "$p2 $p1"
            val norm2 = if (isArabic) normalizeArabic(phrase2) else phrase2
            listOfNotNull(builtInNextWords[phrase2], builtInNextWords[norm2], nextWordsMap[phrase2], nextWordsMap[norm2])
                .forEach { list ->
                    list.forEachIndexed { idx, w ->
                        addCandidate(w, 5600f - (idx * 210f))
                    }
                }
        }

        // 4. Single preceding word bigrams
        if (p1.isNotEmpty()) {
            val norm1 = if (isArabic) normalizeArabic(p1) else p1
            listOfNotNull(builtInNextWords[p1], builtInNextWords[norm1], nextWordsMap[p1], nextWordsMap[norm1])
                .forEach { list ->
                    list.forEachIndexed { idx, w ->
                        addCandidate(w, 3800f - (idx * 180f))
                    }
                }
        }

        if (candidateScores.isEmpty()) {
            val defaults = if (isArabic) {
                listOf("\u0641\u064a", "\u0645\u0646", "\u0639\u0644\u0649", "\u064a\u0627", "\u062a\u0645\u0627\u0645", "\u062c\u062f\u0627", "\u0643\u062a\u064a\u0631", "\u0645\u0639\u0627\u0643", "\u0625\u0646 \u0634\u0627\u0621 \u0627\u0644\u0644\u0647", "\u0627\u0644\u062d\u0645\u062f \u0644\u0644\u0647")
            } else {
                listOf("to", "the", "and", "it", "is", "for", "you", "in", "with", "that")
            }
            return defaults.filter { isMatchingLanguage(it, isArabic) }.take(limit)
        }

        val dedup = LinkedHashSet<String>()
        return candidateScores.entries
            .sortedByDescending { it.value }
            .mapNotNull { entry ->
                val norm = if (isArabic) normalizeArabic(entry.key) else entry.key.lowercase()
                if (dedup.add(norm)) entry.key else null
            }
            .take(limit)
    }

    fun getNextWords(previousWord: String, isArabic: Boolean, limit: Int = 8): List<String> {
        val list = if (previousWord.isNotBlank()) listOf(previousWord.trim()) else emptyList()
        return getNextWords(list, isArabic, limit)
    }

    /**
     * Sub-millisecond SymSpell + Spatial Touch-Coordinate spelling correction.
     */
    private var lastTypoQuery: String? = null
    private var lastTypoIsArabic: Boolean = false
    private var lastTypoResult: List<String> = emptyList()

    fun getTypoCorrections(
        word: String,
        isArabic: Boolean,
        limit: Int = 5,
        touchPoints: List<SpatialDecoder.TouchPoint> = emptyList()
    ): List<String> {
        val query = if (isArabic) normalizeArabic(word) else word.trim().lowercase()
        if (query.length < 2) return emptyList()

        val useCache = touchPoints.isEmpty()
        if (useCache && query == lastTypoQuery && isArabic == lastTypoIsArabic) {
            return lastTypoResult.take(limit)
        }

        val results = mutableListOf<String>()
        val seenResultKeys = HashSet<String>()

        // 1. Instant check for common manual overrides / contractions
        val override = commonTypoOverrides[query]
        if (override != null) {
            for (o in override) {
                if (isMatchingLanguage(o, isArabic)) {
                    val cased = matchCasing(word, o)
                    val cKey = if (isArabic) normalizeArabic(cased) else cased.lowercase()
                    if (seenResultKeys.add(cKey)) results.add(cased)
                }
            }
        }

        if (!isArabic) {
            val contraction = contractionsMap[query]
            if (contraction != null && isMatchingLanguage(contraction, false)) {
                val cased = matchCasing(word, contraction)
                if (seenResultKeys.add(cased.lowercase())) results.add(cased)
            }
        }

        val symSpell = getSymSpell(isArabic)
        val candidatePool = ArrayList<SymSpellIndex.Hit>(64)
        val seenKeys = HashSet<String>(64)

        // 2. SymSpell O(1) delete-index lookup across full indexed vocabulary
        for (hit in symSpell.lookupCandidates(query, maxCandidates = 56)) {
            if (seenKeys.add(hit.key)) {
                candidatePool.add(hit)
            }
        }

        // 3. Personal user habits (high-frequency user words)
        val topUserWords = UserHabitsManager.getTopLearnedWords(isArabic, limit = 80)
        topUserWords.forEachIndexed { idx, uWord ->
            val uKey = if (isArabic) normalizeArabic(uWord) else uWord.lowercase()
            if (isMatchingLanguage(uWord, isArabic) && seenKeys.add(uKey)) {
                candidatePool.add(SymSpellIndex.Hit(-1, uKey, uWord, rank = 50 + idx * 5))
            }
        }

        val maxAllowedDist = if (query.length <= 4) 1.65f else 2.65f
        val maxLenDiff = if (query.length <= 4) 1 else 3

        val scoredCandidates = ArrayList<Pair<String, Float>>(candidatePool.size)
        for (hit in candidatePool) {
            val key = hit.key
            if (kotlin.math.abs(key.length - query.length) > maxLenDiff) continue

            val dist = SpatialDecoder.spatialDistance(query, key, isArabic, touchPoints)
            if (dist <= maxAllowedDist) {
                val userFreq = UserHabitsManager.getWordFrequency(hit.word)
                val score = SpatialDecoder.scoreCandidate(
                    query = query,
                    candidateKey = key,
                    rank = hit.rank,
                    isExactOrPrefix = false,
                    editDistance = dist,
                    userFreq = userFreq,
                    bigramCount = 0,
                    trigramCount = 0,
                    assetNextWordPos = -1
                )
                scoredCandidates.add(hit.word to score)
            }
        }

        scoredCandidates.sortByDescending { it.second }

        for ((candWord, _) in scoredCandidates) {
            if (results.size >= limit) break
            val cKey = if (isArabic) normalizeArabic(candWord) else candWord.lowercase()
            if (seenResultKeys.add(cKey)) {
                results.add(matchCasing(word, candWord))
            }
        }

        if (useCache) {
            lastTypoQuery = query
            lastTypoIsArabic = isArabic
            lastTypoResult = results
        }

        return results.take(limit)
    }

    fun getTypoCorrections(word: String, isArabic: Boolean, limit: Int = 5): List<String> {
        return getTypoCorrections(word, isArabic, limit, emptyList())
    }

    private fun binarySearchStart(keys: Array<String>, prefix: String): Int {
        var low = 0
        var high = keys.size - 1
        var ans = keys.size
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (keys[mid] >= prefix) {
                ans = mid
                high = mid - 1
            } else {
                low = mid + 1
            }
        }
        return ans
    }

    /**
     * Built-in fallback word completions for essential terms so suggestions work instantaneously.
     */
    private val builtInEnglishWords = listOf(
        "government", "govern", "governing", "governor", "because", "receive", "receiving", "received", "definitely",
        "food", "football", "foot", "footage", "footprint", "footwear", "fool", "foolish",
        "help", "helpful", "helping", "helped", "hello", "helicopter", "helmet",
        "happy", "happiness", "happily", "happened", "happening",
        "love", "lovely", "loving", "loved", "lover",
        "sad", "sadness", "sadly",
        "test", "testing", "tested", "tests", "tester", "testimony",
        "let", "let's", "lets", "letter", "letters", "letting",
        "good", "goodbye", "goodness", "goods",
        "thank", "thanks", "thankful", "thanking", "thanked",
        "fire", "firewall", "fireman", "fireworks", "firefox",
        "magic", "magical", "magician",
        "secret", "secretary", "secrets", "secretly",
        "apple", "apply", "application", "applied", "app",
        "water", "watch", "watching", "watched",
        "people", "person", "personal", "personality",
        "time", "timer", "times", "timeline"
    )

    private val builtInArabicWords = listOf(
        "\u0643\u062a\u0627\u0628", "\u0643\u062a\u0627\u0628\u0629", "\u0643\u062a\u0627\u0628\u064a", "\u0643\u062a\u0628", "\u0643\u0627\u062a\u0628", "\u0645\u0643\u062a\u0648\u0628", "\u0643\u062a\u0627\u0626\u0628",
        "\u0637\u0639\u0627\u0645", "\u0627\u0643\u0644", "\u0648\u062c\u0628\u0629", "\u0645\u0637\u0639\u0645", "\u0627\u0637\u0639\u0645\u0629",
        "\u0643\u0648\u0631\u0629", "\u0643\u0631\u0629", "\u0642\u062f\u0645", "\u0645\u0628\u0627\u0631\u0627\u0629", "\u0645\u0644\u0639\u0628", "\u0627\u0647\u062f\u0627\u0641",
        "\u0642\u062f\u0645", "\u0627\u0642\u062f\u0627\u0645", "\u0642\u062f\u064a\u0645", "\u0642\u062f\u0627\u0645",
        "\u0641\u0631\u062d", "\u0641\u0631\u062d\u0627\u0646", "\u0641\u0631\u062d\u0627\u0646\u0629", "\u0627\u0641\u0631\u0627\u062d", "\u0633\u0639\u064a\u062f", "\u0633\u0639\u0627\u062f\u0629",
        "\u062d\u0632\u0646", "\u062d\u0632\u064a\u0646", "\u062d\u0632\u064a\u0646\u0629", "\u0627\u062d\u0632\u0627\u0646", "\u0632\u0639\u0644\u0627\u0646",
        "\u062d\u0628", "\u062d\u0628\u064a\u0628\u064a", "\u062d\u0628\u064a\u0628\u062a\u064a", "\u0628\u062d\u0628\u0643", "\u0645\u062d\u0628\u0629",
        "\u0634\u0643\u0631\u0627", "\u0634\u0627\u0643\u0631", "\u0645\u0634\u0643\u0648\u0631", "\u062a\u0633\u0644\u0645", "\u064a\u0633\u0644\u0645\u0648",
        "\u0635\u0628\u0627\u062d", "\u0635\u0628\u0627\u062d \u0627\u0644\u062e\u064a\u0631", "\u0635\u0628\u0627\u062d \u0627\u0644\u0648\u0631\u062f", "\u0635\u0628\u0627\u062d \u0627\u0644\u0646\u0648\u0631",
        "\u0645\u0633\u0627\u0621", "\u0645\u0633\u0627\u0621 \u0627\u0644\u062e\u064a\u0631", "\u0645\u0633\u0627\u0621 \u0627\u0644\u0646\u0648\u0631",
        "\u0627\u0644\u062d\u0645\u062f", "\u0627\u0644\u062d\u0645\u062f \u0644\u0644\u0647", "\u0644\u0644\u0647", "\u0625\u0646", "\u0625\u0646 \u0634\u0627\u0621 \u0627\u0644\u0644\u0647", "\u062a\u0645\u0627\u0645", "\u0645\u0631\u062d\u0628\u0627",
        "\u0627\u0644\u0633\u0644\u0627\u0645", "\u0639\u0644\u064a\u0643\u0645", "\u0648\u0631\u062d\u0645\u0629", "\u0648\u0628\u0631\u0643\u0627\u062a\u0647", "\u0623\u0647\u0644\u0627", "\u0648\u0633\u0647\u0644\u0627", "\u0628\u062e\u064a\u0631", "\u0643\u064a\u0641", "\u062d\u0627\u0644\u0643",
        "\u0645\u0645\u0643\u0646", "\u0641\u0636\u0644\u0643", "\u0639\u0641\u0648\u0627", "\u0645\u0639\u0644\u0634", "\u0622\u0633\u0641", "\u0645\u0628\u0631\u0648\u0643", "\u0627\u0644\u064a\u0648\u0645", "\u0628\u0643\u0631\u0629", "\u0623\u0645\u0633",
        "\u0627\u0644\u0646\u0647\u0627\u0631\u062f\u0629", "\u0627\u0644\u0628\u064a\u062a", "\u0627\u0644\u0634\u063a\u0644", "\u0627\u0644\u0639\u0645\u0644", "\u0627\u0644\u0648\u0642\u062a", "\u0627\u0644\u062f\u0646\u064a\u0627", "\u0627\u0644\u062d\u064a\u0627\u0629", "\u0627\u0644\u0646\u0627\u0633", "\u0635\u062f\u064a\u0642\u064a",
        "\u064a\u0639\u0646\u064a", "\u0639\u0634\u0627\u0646", "\u0639\u0644\u0634\u0627\u0646", "\u0643\u0648\u064a\u0633", "\u062c\u0645\u064a\u0644", "\u0631\u0627\u0626\u0639", "\u0645\u0645\u062a\u0627\u0632", "\u0637\u064a\u0628", "\u062d\u0644\u0648"
    )

    /**
     * Unified Suggestion Pipeline:
     * 1. Personal dictionary priority
     * 2. Contractions & direct typo overrides
     * 3. SymSpell + Spatial touch-coordinate decoding + prefix completions scored jointly
     * 4. Missed-space compound word splitting (e.g. "iam" -> "I am", "thankyou" -> "thank you")
     * 5. Multi-word n-gram next-word prediction + UserHabitsManager personalization
     */
    fun getContextualSuggestions(
        currentWord: String,
        previousWords: List<String>,
        isArabic: Boolean,
        limit: Int = 3,
        touchPoints: List<SpatialDecoder.TouchPoint> = emptyList()
    ): List<SuggestionItem> {
        val result = mutableListOf<SuggestionItem>()
        val seenWords = HashSet<String>()

        val prefix = currentWord.trim()

        if (prefix.isNotEmpty()) {
            val query = if (isArabic) normalizeArabic(prefix) else prefix.lowercase()
            val wordCompletions = mutableListOf<SuggestionItem>()

            // 0. Self / Personal Dictionary (Highest Priority: typing first 2 or 3 letters brings custom word)
            if (prefix.length >= 2) {
                val selfMatches = SelfDictionaryManager.getMatchingWords(prefix, isArabic, limit = 3)
                for (sw in selfMatches) {
                    val sKey = if (isArabic) normalizeArabic(sw) else sw.lowercase()
                    if (seenWords.add(sKey)) {
                        wordCompletions.add(SuggestionItem(text = sw, isEmoji = false, isPrimary = false, isCorrection = false))
                    }
                }
            }

            // 1. Contractions check (English only)
            if (!isArabic) {
                val contractionMatch = contractionsMap[query]
                if (contractionMatch != null && isMatchingLanguage(contractionMatch, false)) {
                    val cased = matchCasing(prefix, contractionMatch)
                    val cKey = cased.lowercase()
                    if (seenWords.add(cKey)) {
                        wordCompletions.add(SuggestionItem(text = cased, isEmoji = false, isPrimary = false, isCorrection = false))
                    }
                }
            }

            // 2. Explicit direct typo override
            val explicitTypo = commonTypoOverrides[query]?.firstOrNull()
            if (explicitTypo != null && isMatchingLanguage(explicitTypo, isArabic)) {
                val cased = matchCasing(prefix, explicitTypo)
                val cKey = if (isArabic) normalizeArabic(cased) else cased.lowercase()
                if (seenWords.add(cKey)) {
                    wordCompletions.add(SuggestionItem(text = cased, isEmoji = false, isPrimary = false, isCorrection = false))
                }
            }

            // 3. Unified Candidate Gathering (Prefixes + SymSpell Corrections + Missed-Space Splits)
            data class ScoredCandidate(
                val word: String,
                val key: String,
                val rank: Int,
                val isPrefix: Boolean,
                val editDist: Float,
                val directScoreOverride: Float? = null
            )

            val candidatePool = ArrayList<ScoredCandidate>(64)
            val poolKeys = HashSet<String>(64)

            // A. User habits matching prefix
            val learnedWords = UserHabitsManager.getLearnedCompletions(prefix, isArabic, limit = 6)
            for (lw in learnedWords) {
                if (isMatchingLanguage(lw, isArabic)) {
                    val lKey = if (isArabic) normalizeArabic(lw) else lw.lowercase()
                    if (poolKeys.add(lKey)) {
                        candidatePool.add(ScoredCandidate(lw, lKey, rank = 10, isPrefix = true, editDist = 0f))
                    }
                }
            }

            // B. Dictionary prefix search (binary search start)
            // Area 4 fix #1 — single-letter prefixes NEVER scan the
            // alphabetical array: maxScan = 3500 truncates "s" (17,550
            // s-words), so "so" (9,160th), "should" (6,014th) and "see"
            // (3,515th) could never appear. Instead serve the top
            // SINGLE_LETTER_PREFIX_LIMIT by rank from the frequency-ordered
            // list (enFrequentEntries / arFrequentEntries: first 10,000 /
            // 5,000 entries by file order, built in init() and previously
            // never read — dead code until now). Same shape for 1-letter
            // Arabic prefixes now that the Arabic dict has grown (1700
            // words; arFrequentEntries covers all of it). The joint
            // scorer below still ranks these candidates against learned
            // words / built-ins / context, so only the best surface.
            var bestPrefixRank = Int.MAX_VALUE
            if (isLoaded) {
                if (query.length == 1) {
                    val frequent = if (isArabic) arFrequentEntries else enFrequentEntries
                    var taken = 0
                    for (entry in frequent) {
                        if (taken >= SINGLE_LETTER_PREFIX_LIMIT) break
                        if (!entry.key.startsWith(query)) continue
                        if (entry.rank < bestPrefixRank) bestPrefixRank = entry.rank
                        if (isMatchingLanguage(entry.word, isArabic) && poolKeys.add(entry.key)) {
                            candidatePool.add(ScoredCandidate(entry.word, entry.key, entry.rank, isPrefix = true, editDist = 0f))
                            taken++
                        }
                    }
                } else {
                    val keys = if (isArabic) arKeys else enKeys
                    val entries = if (isArabic) arEntries else enEntries
                    val startIdx = binarySearchStart(keys, query)
                    val maxScan = 3500
                    var scanned = 0
                    var idx = startIdx

                    while (idx < keys.size && scanned < maxScan) {
                        val k = keys[idx]
                        if (!k.startsWith(query)) break
                        val entry = entries[idx]
                        if (entry.rank < bestPrefixRank) bestPrefixRank = entry.rank
                        if (isMatchingLanguage(entry.word, isArabic) && poolKeys.add(entry.key)) {
                            candidatePool.add(ScoredCandidate(entry.word, entry.key, entry.rank, isPrefix = true, editDist = 0f))
                        }
                        idx++
                        scanned++
                    }
                }
            }

            // C. Built-in core words matching prefix
            val builtInList = if (isArabic) builtInArabicWords else builtInEnglishWords
            for (bw in builtInList) {
                val bKey = if (isArabic) normalizeArabic(bw) else bw.lowercase()
                if (bKey.startsWith(query) && isMatchingLanguage(bw, isArabic) && poolKeys.add(bKey)) {
                    bestPrefixRank = min(bestPrefixRank, 150)
                    candidatePool.add(ScoredCandidate(bw, bKey, rank = 150, isPrefix = true, editDist = 0f))
                }
            }

            // D. SymSpell + Spatial Touch-Coordinate Typo Candidates
            // Trigger whenever prefix isn't a common word or has only obscure matches (rank > 12000)
            val symSpell = getSymSpell(isArabic)
            val selfRank = symSpell.getBestRank(query)
            val isCommonWordOrPrefix = (selfRank != null && selfRank < 12000) || bestPrefixRank < 12000
            if (prefix.length >= 2 && !isCommonWordOrPrefix) {
                val symHits = symSpell.lookupCandidates(query, maxCandidates = 48)
                val maxAllowedDist = if (query.length <= 4) 1.65f else 2.65f
                val maxLenDiff = if (query.length <= 4) 1 else 3
                for (hit in symHits) {
                    if (kotlin.math.abs(hit.key.length - query.length) > maxLenDiff) continue
                    if (poolKeys.contains(hit.key)) continue
                    val dist = SpatialDecoder.spatialDistance(query, hit.key, isArabic, touchPoints)
                    if (dist <= maxAllowedDist && poolKeys.add(hit.key)) {
                        candidatePool.add(ScoredCandidate(hit.word, hit.key, hit.rank, isPrefix = false, editDist = dist))
                    }
                }

                // Also evaluate user's top learned words for typo recovery
                val topUser = UserHabitsManager.getTopLearnedWords(isArabic, limit = 50)
                topUser.forEachIndexed { uIdx, uWord ->
                    val uKey = if (isArabic) normalizeArabic(uWord) else uWord.lowercase()
                    if (isMatchingLanguage(uWord, isArabic) && kotlin.math.abs(uKey.length - query.length) <= maxLenDiff && !poolKeys.contains(uKey)) {
                        val dist = SpatialDecoder.spatialDistance(query, uKey, isArabic, touchPoints)
                        if (dist <= maxAllowedDist && poolKeys.add(uKey)) {
                            candidatePool.add(ScoredCandidate(uWord, uKey, rank = 40 + uIdx * 5, isPrefix = false, editDist = dist))
                        }
                    }
                }
            }

            // E. Missed-Space Compound Word Splits (e.g. "iam" -> "I am", "thankyou" -> "thank you")
            if (query.length >= 3 && !isCommonWordOrPrefix) {
                val splits = symSpell.findBestSplits(
                    query = query,
                    isArabic = isArabic,
                    maxRankThreshold = 12000,
                    bigramBonusProvider = { l, r -> bigramScoreBetween(l, r, isArabic) }
                )
                for (split in splits.take(2)) {
                    val phrase = "${split.leftWord} ${split.rightWord}"
                    val phraseKey = if (isArabic) normalizeArabic(phrase) else phrase.lowercase()
                    if (isMatchingLanguage(phrase, isArabic) && poolKeys.add(phraseKey)) {
                        candidatePool.add(
                            ScoredCandidate(
                                word = phrase,
                                key = phraseKey,
                                rank = min(split.leftRank, split.rightRank),
                                isPrefix = false,
                                editDist = 0.5f,
                                directScoreOverride = split.score
                            )
                        )
                    }
                }
            }

            // 4. Unified Joint Probabilistic Scoring
            val p1 = previousWords.getOrNull(0)?.trim()?.lowercase() ?: ""
            val p2 = previousWords.getOrNull(1)?.trim()?.lowercase() ?: ""
            val scoredList = ArrayList<Pair<ScoredCandidate, Float>>(candidatePool.size)

            for (cand in candidatePool) {
                val score = cand.directScoreOverride ?: run {
                    val userFreq = UserHabitsManager.getWordFrequency(cand.word)
                    val biCount = if (p1.isNotEmpty()) UserHabitsManager.getBigramScore(p1, cand.word) else 0
                    val triCount = if (p1.isNotEmpty() && p2.isNotEmpty()) UserHabitsManager.getTrigramScore(p2, p1, cand.word) else 0
                    val assetPos = assetNextWordPosition(p1, p2, cand.key, isArabic)

                    SpatialDecoder.scoreCandidate(
                        query = query,
                        candidateKey = cand.key,
                        rank = cand.rank,
                        isExactOrPrefix = cand.isPrefix,
                        editDistance = cand.editDist,
                        userFreq = userFreq,
                        bigramCount = biCount,
                        trigramCount = triCount,
                        assetNextWordPos = assetPos
                    )
                }
                scoredList.add(cand to score)
            }

            scoredList.sortByDescending { it.second }

            for ((cand, _) in scoredList) {
                if (isMatchingLanguage(cand.word, isArabic) && seenWords.add(cand.key)) {
                    val cased = if (!isArabic) matchCasing(prefix, cand.word) else cand.word
                    wordCompletions.add(SuggestionItem(text = cased, isEmoji = false, isPrimary = false, isCorrection = false))
                }
            }

            // 5. Morphological extensions if prefix is a known word
            if (isKnownWord(prefix, isArabic)) {
                val morphForms = getMorphologicalForms(prefix, isArabic)
                for (form in morphForms) {
                    if (isKnownWord(form, isArabic) && isMatchingLanguage(form, isArabic)) {
                        val formKey = if (isArabic) normalizeArabic(form) else form.lowercase()
                        if (seenWords.add(formKey)) {
                            wordCompletions.add(SuggestionItem(text = form, isEmoji = false, isPrimary = false, isCorrection = false))
                        }
                    }
                }
            }

            // Take top completions strictly in requested language
            for (cand in wordCompletions) {
                if (result.size >= limit) break
                if (isMatchingLanguage(cand.text, isArabic) && result.none { it.text.equals(cand.text, ignoreCase = true) }) {
                    result.add(cand.copy(isPrimary = false, isCorrection = false))
                }
            }

            // Backfill if fewer than limit
            if (result.size < limit) {
                for (fw in topWords(isArabic, limit = limit)) {
                    if (result.size >= limit) break
                    if (isMatchingLanguage(fw, isArabic) && result.none { it.text.equals(fw, ignoreCase = true) }) {
                        result.add(SuggestionItem(text = fw, isEmoji = false, isPrimary = false, isCorrection = false))
                    }
                }
            }

        } else if (previousWords.isNotEmpty()) {
            // Next-word prediction using previous words
            val nextWords = getNextWords(previousWords, isArabic, limit = limit)
            for (nw in nextWords) {
                if (result.size >= limit) break
                if (isMatchingLanguage(nw, isArabic)) {
                    val nwKey = if (isArabic) normalizeArabic(nw) else nw.lowercase()
                    if (seenWords.add(nwKey)) {
                        result.add(SuggestionItem(text = nw, isEmoji = false, isNextWord = true, isPrimary = false, isCorrection = false))
                    }
                }
            }

            if (result.size < limit) {
                val userTop = UserHabitsManager.getTopLearnedWords(isArabic, limit = limit)
                for (ut in userTop) {
                    if (result.size >= limit) break
                    if (isMatchingLanguage(ut, isArabic)) {
                        val utKey = if (isArabic) normalizeArabic(ut) else ut.lowercase()
                        if (seenWords.add(utKey)) {
                            result.add(SuggestionItem(text = ut, isEmoji = false, isNextWord = true, isPrimary = false, isCorrection = false))
                        }
                    }
                }
            }

            if (result.size < limit) {
                for (fw in topWords(isArabic, limit = limit)) {
                    if (result.size >= limit) break
                    if (isMatchingLanguage(fw, isArabic)) {
                        val fwKey = if (isArabic) normalizeArabic(fw) else fw.lowercase()
                        if (seenWords.add(fwKey)) {
                            result.add(SuggestionItem(text = fw, isEmoji = false, isNextWord = true, isPrimary = false, isCorrection = false))
                        }
                    }
                }
            }

        } else {
            // Default top words when input is completely empty: user's learned words in language first
            val userTop = UserHabitsManager.getTopLearnedWords(isArabic, limit = limit)
            for (ut in userTop) {
                if (result.size >= limit) break
                if (isMatchingLanguage(ut, isArabic)) {
                    val utKey = if (isArabic) normalizeArabic(ut) else ut.lowercase()
                    if (seenWords.add(utKey)) {
                        result.add(SuggestionItem(text = ut, isEmoji = false, isNextWord = true, isPrimary = false, isCorrection = false))
                    }
                }
            }

            for (fw in topWords(isArabic, limit = limit)) {
                if (result.size >= limit) break
                if (isMatchingLanguage(fw, isArabic)) {
                    val fwKey = if (isArabic) normalizeArabic(fw) else fw.lowercase()
                    if (seenWords.add(fwKey)) {
                        result.add(SuggestionItem(text = fw, isEmoji = false, isNextWord = true, isPrimary = false, isCorrection = false))
                    }
                }
            }
        }

        return result
            .filter { !it.isEmoji && isMatchingLanguage(it.text, isArabic) }
            .take(limit)
    }

    fun getContextualSuggestions(
        currentWord: String,
        previousWords: List<String>,
        isArabic: Boolean,
        limit: Int = 3
    ): List<SuggestionItem> {
        return getContextualSuggestions(currentWord, previousWords, isArabic, limit, emptyList())
    }

    fun getContextualSuggestions(
        currentWord: String,
        previousWord: String,
        isArabic: Boolean,
        limit: Int = 3
    ): List<SuggestionItem> {
        val list = if (previousWord.isNotBlank()) listOf(previousWord.trim()) else emptyList()
        return getContextualSuggestions(currentWord, list, isArabic, limit, emptyList())
    }

    /**
     * Classic suggestions helper.
     */
    fun suggestions(prefix: String, isArabic: Boolean, limit: Int = 3): List<String> {
        val list = getContextualSuggestions(prefix, emptyList(), isArabic, limit)
        return list.filter { !it.isEmoji && isMatchingLanguage(it.text, isArabic) }.map { it.text }
    }

    /**
     * Records a word (or multi-word phrase from missed-space splitting) typed or chosen by the user.
     * Area 4: [fromSuggestionTap] marks words the user explicitly tapped on
     * a suggestion chip (CustomKeyboardService suggestion-chip onClick only);
     * they are learned with UserHabitsManager.SUGGESTION_TAP_WEIGHT (3)
     * instead of TYPED_WORD_WEIGHT (1), because a tap is a deliberate
     * confirmation. Plain typing / space / punctuation call sites leave the
     * default false. Single-letter words ("I", "a") are learned now too
     * (was length >= 2).
     */
    fun recordUsedWord(word: String, prevWord: String? = null, prevPrevWord: String? = null, fromSuggestionTap: Boolean = false) {
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return

        if (trimmed.contains(' ')) {
            val parts = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
            var p2 = prevPrevWord
            var p1 = prevWord
            for (part in parts) {
                recordUsedWord(part, p1, p2, fromSuggestionTap)
                p2 = p1
                p1 = part
            }
            return
        }

        if (trimmed.isNotEmpty()) {
            val weight = if (fromSuggestionTap) UserHabitsManager.SUGGESTION_TAP_WEIGHT else UserHabitsManager.TYPED_WORD_WEIGHT
            UserHabitsManager.recordWord(trimmed, prevWord, prevPrevWord, weight)
            synchronized(recentUserWords) {
                recentUserWords.remove(trimmed)
                recentUserWords.add(trimmed)
                if (recentUserWords.size > 400) {
                    val it = recentUserWords.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
            }
        }
    }

    /**
     * Top frequently used words when no prefix has been typed yet.
     */
    fun topWords(isArabic: Boolean, limit: Int = 3): List<String> {
        return if (isArabic) {
            listOf("\u0634\u0643\u0631\u0627", "\u062a\u0645\u0627\u0645", "\u0645\u0631\u062d\u0628\u0627", "\u0625\u0646 \u0634\u0627\u0621 \u0627\u0644\u0644\u0647", "\u0627\u0644\u062d\u0645\u062f \u0644\u0644\u0647", "\u0623\u0646\u0627", "\u0641\u064a", "\u0639\u0644\u0649").take(limit)
        } else {
            listOf("Hello", "OK", "Thanks", "the", "to", "and", "I", "you").take(limit)
        }
    }
}
