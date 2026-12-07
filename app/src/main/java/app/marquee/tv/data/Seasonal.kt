package app.marquee.tv.data

import android.content.Context
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Calendar
import java.util.Locale
import kotlin.random.Random

/**
 * A holiday row near the top of Home that changes with the calendar:
 * Halloween through October, Thanksgiving, then Christmas, and so on.
 *
 * It's built from movies that are about the holiday, not ones that merely
 * have the word in the title:
 *  1. a hand-picked list of well-known films for each holiday (found in
 *     Cinemeta by title and year, and remembered),
 *  2. with a TMDB key, everything TMDB tags with the holiday's themes,
 *  3. for a few holidays, the matching genre to fill the row (horror for
 *     Halloween, romance for Valentine's).
 * The order is reshuffled every day.
 */
object Seasonal {
    private data class Holiday(
        val key: String,
        val title: String,
        val picks: List<Pair<String, Int>>,     // title to year
        val tmdbKeywords: List<String>,
        val genreFill: String?,
    )

    private lateinit var idCache: android.content.SharedPreferences

    fun init(context: Context) {
        idCache = context.getSharedPreferences("holiday_ids", Context.MODE_PRIVATE)
    }

    private val thanksgiving = Holiday(
        "thanksgiving", "Thanksgiving movies",
        listOf(
            "Planes, Trains and Automobiles" to 1987, "Home for the Holidays" to 1995, "Pieces of April" to 2003,
            "The Ice Storm" to 1997, "Hannah and Her Sisters" to 1986, "Addams Family Values" to 1993,
            "Dutch" to 1991, "Free Birds" to 2013, "Krisha" to 2015, "The Humans" to 2021,
            "Scent of a Woman" to 1992, "Avalon" to 1990, "Tower Heist" to 2011, "Son in Law" to 1993,
            "What's Cooking?" to 2000, "Friendsgiving" to 2020, "The Myth of Fingerprints" to 1997,
            "Alice's Restaurant" to 1969, "The Oath" to 2018, "Miracle on 34th Street" to 1947,
            "A Charlie Brown Thanksgiving" to 1973, "Prisoners" to 2013, "Thanksgiving" to 2023,
            "Blood Rage" to 1987, "The House of Yes" to 1997, "Grown Ups" to 2010,
        ),
        listOf("thanksgiving", "family reunion", "family dinner"),
        null,
    )

    private val christmas = Holiday(
        "christmas", "Christmas movies",
        listOf(
            "Elf" to 2003, "Home Alone" to 1990, "Home Alone 2: Lost in New York" to 1992,
            "National Lampoon's Christmas Vacation" to 1989, "A Christmas Story" to 1983,
            "It's a Wonderful Life" to 1946, "Love Actually" to 2003, "The Polar Express" to 2004,
            "How the Grinch Stole Christmas" to 2000, "The Grinch" to 2018, "Die Hard" to 1988,
            "The Holiday" to 2006, "Miracle on 34th Street" to 1994, "The Santa Clause" to 1994,
            "Jingle All the Way" to 1996, "Scrooged" to 1988, "The Muppet Christmas Carol" to 1992,
            "Klaus" to 2019, "Arthur Christmas" to 2011, "Bad Santa" to 2003, "Four Christmases" to 2008,
            "The Family Stone" to 2005, "Gremlins" to 1984, "The Nightmare Before Christmas" to 1993,
            "White Christmas" to 1954, "Christmas with the Kranks" to 2004, "Fred Claus" to 2007,
            "Office Christmas Party" to 2016, "Last Christmas" to 2019, "The Night Before" to 2015,
            "Noelle" to 2019, "The Christmas Chronicles" to 2018, "Krampus" to 2015, "Violent Night" to 2022,
            "Spirited" to 2022, "Happiest Season" to 2020, "A Bad Moms Christmas" to 2017,
            "Jingle Jangle: A Christmas Journey" to 2020, "Deck the Halls" to 2006, "Holiday Inn" to 1942,
            "The Bishop's Wife" to 1947, "The Best Man Holiday" to 2013, "Black Christmas" to 1974,
            "Surviving Christmas" to 2004, "Daddy's Home 2" to 2017, "Love Hard" to 2021,
        ),
        listOf("christmas", "santa claus", "christmas eve", "christmas party"),
        null,
    )

    private val halloween = Holiday(
        "halloween", "Halloween: something scary",
        listOf(
            "Halloween" to 1978, "Hocus Pocus" to 1993, "Trick 'r Treat" to 2007, "Beetlejuice" to 1988,
            "Coraline" to 2009, "ParaNorman" to 2012, "The Addams Family" to 1991, "Ghostbusters" to 1984,
            "Scream" to 1996, "The Exorcist" to 1973, "The Conjuring" to 2013, "Insidious" to 2010,
            "Hereditary" to 2018, "It" to 2017, "A Nightmare on Elm Street" to 1984,
            "Friday the 13th" to 1980, "The Shining" to 1980, "Halloweentown" to 1998, "Monster House" to 2006,
            "Corpse Bride" to 2005, "Sleepy Hollow" to 1999, "Frankenweenie" to 2012,
            "Hotel Transylvania" to 2012, "Practical Magic" to 1998, "The Witches" to 1990, "Poltergeist" to 1982,
            "The Cabin in the Woods" to 2011, "Get Out" to 2017, "Us" to 2019, "Hubie Halloween" to 2020,
            "Shaun of the Dead" to 2004, "Zombieland" to 2009, "What We Do in the Shadows" to 2014,
            "The Others" to 2001, "The Ring" to 2002, "Paranormal Activity" to 2007,
        ),
        listOf("halloween", "haunted house", "trick or treating", "witch"),
        "Horror",
    )

    private val newYear = Holiday(
        "newyear", "New Year's Eve",
        listOf(
            "When Harry Met Sally..." to 1989, "New Year's Eve" to 2011, "200 Cigarettes" to 1999,
            "The Poseidon Adventure" to 1972, "Trading Places" to 1983, "Strange Days" to 1995,
            "Holiday" to 1938, "The Apartment" to 1960, "Bridget Jones's Diary" to 2001, "Four Rooms" to 1995,
            "About Time" to 2013, "Ghostbusters II" to 1989, "Sleepless in Seattle" to 1993,
        ),
        listOf("new year's eve", "new year"),
        "Comedy",
    )

    private val valentines = Holiday(
        "valentines", "Valentine's: romance",
        listOf(
            "The Notebook" to 2004, "Pride & Prejudice" to 2005, "Titanic" to 1997,
            "When Harry Met Sally..." to 1989, "Notting Hill" to 1999, "Crazy, Stupid, Love." to 2011,
            "La La Land" to 2016, "About Time" to 2013, "10 Things I Hate About You" to 1999,
            "Sleepless in Seattle" to 1993, "You've Got Mail" to 1998, "Pretty Woman" to 1990,
            "The Proposal" to 2009, "Crazy Rich Asians" to 2018, "Valentine's Day" to 2010,
            "50 First Dates" to 2004, "Before Sunrise" to 1995, "Eternal Sunshine of the Spotless Mind" to 2004,
            "Silver Linings Playbook" to 2012, "The Princess Bride" to 1987, "Dirty Dancing" to 1987,
            "Ghost" to 1990, "A Walk to Remember" to 2002, "The Fault in Our Stars" to 2014,
            "How to Lose a Guy in 10 Days" to 2003, "Sweet Home Alabama" to 2002, "13 Going on 30" to 2004,
            "Love & Basketball" to 2000,
        ),
        listOf("valentine's day", "romantic comedy"),
        "Romance",
    )

    private val stPatricks = Holiday(
        "stpatricks", "St. Patrick's Day",
        listOf(
            "The Quiet Man" to 1952, "Leap Year" to 2010, "P.S. I Love You" to 2007, "The Boondock Saints" to 1999,
            "Waking Ned Devine" to 1998, "Brooklyn" to 2015, "The Commitments" to 1991, "Sing Street" to 2016,
            "Once" to 2007, "The Secret of Kells" to 2009, "Song of the Sea" to 2014, "Wolfwalkers" to 2020,
            "Darby O'Gill and the Little People" to 1959, "The Banshees of Inisherin" to 2022,
            "The Departed" to 2006, "In Bruges" to 2008, "The Guard" to 2011, "Belfast" to 2021, "Far and Away" to 1992,
        ),
        listOf("ireland", "irish"),
        null,
    )

    private val july4 = Holiday(
        "july4", "Fourth of July",
        listOf(
            "Independence Day" to 1996, "Jaws" to 1975, "Born on the Fourth of July" to 1989, "The Sandlot" to 1993,
            "1776" to 1972, "National Treasure" to 2004, "The Patriot" to 2000, "Top Gun" to 1986,
            "Air Force One" to 1997, "Yankee Doodle Dandy" to 1942, "Captain America: The First Avenger" to 2011,
            "Forrest Gump" to 1994, "Saving Private Ryan" to 1998, "Glory" to 1989, "Apollo 13" to 1995,
            "Rocky IV" to 1985, "Team America: World Police" to 2004, "Hamilton" to 2020, "Lincoln" to 2012,
            "Mr. Smith Goes to Washington" to 1939,
        ),
        listOf("independence day", "american revolution", "fourth of july"),
        null,
    )

    private val summer = Holiday("summer", "Summer blockbusters", emptyList(), emptyList(), "Action")

    /** Which holiday row to show on a given date, or null outside every season. */
    private fun holidayFor(cal: Calendar): Holiday? {
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        val tg = thanksgivingDay(cal.get(Calendar.YEAR))
        return when {
            m == 10 -> halloween
            m == 11 && d <= tg -> thanksgiving
            (m == 11 && d > tg) || (m == 12 && d <= 26) -> christmas
            (m == 12 && d >= 27) || (m == 1 && d <= 2) -> newYear
            m == 2 && d <= 14 -> valentines
            m == 3 && d in 10..17 -> stPatricks
            (m == 6 && d >= 28) || (m == 7 && d <= 4) -> july4
            m in 6..8 -> summer
            else -> null
        }
    }

    /** Day of month of US Thanksgiving (fourth Thursday of November). */
    private fun thanksgivingDay(year: Int): Int {
        val c = Calendar.getInstance().apply { clear(); set(year, Calendar.NOVEMBER, 1) }
        val firstThursday = 1 + (Calendar.THURSDAY - c.get(Calendar.DAY_OF_WEEK) + 7) % 7
        return firstThursday + 21
    }

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    /** Finds a hand-picked film in Cinemeta by title and year (remembered after the first time). */
    private suspend fun resolve(title: String, year: Int): MetaPreview? {
        val ck = "$title|$year"
        if (::idCache.isInitialized) {
            idCache.getString(ck, null)?.let { id ->
                return if (id == "-") null else MetaPreview(id = id, type = "movie", name = title, releaseInfo = "$year")
            }
        }
        val results = runCatching { Repo.catalog(Repo.cinemeta, "movie", "top", mapOf("search" to title)) }
            .getOrNull() ?: return null            // network trouble: try again next time
        val want = norm(title)
        fun yearOf(m: MetaPreview) = m.releaseInfo?.take(4)?.toIntOrNull()
        val hit = results.firstOrNull { norm(it.name) == want && yearOf(it) == year }
            ?: results.firstOrNull { norm(it.name) == want && yearOf(it)?.let { y -> kotlin.math.abs(y - year) <= 1 } == true }
            ?: results.firstOrNull { yearOf(it) == year && (norm(it.name).startsWith(want) || want.startsWith(norm(it.name))) }
        if (::idCache.isInitialized) idCache.edit().putString(ck, hit?.id ?: "-").apply()
        return hit
    }

    suspend fun build() = coroutineScope {
        val h = holidayFor(Calendar.getInstance())
        if (h == null) {
            Repo.putHomeRow(Repo.SLOT_HOLIDAY, null)
            return@coroutineScope
        }
        val day = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
        val tmdbKey = Repo.prefs.tmdbKey

        val curated = h.picks.map { (t, y) -> async { resolve(t, y) } }
        val tagged = h.tmdbKeywords.map { kw ->
            async { if (tmdbKey != null) runCatching { Tmdb.moviesWithKeyword(tmdbKey, kw, 40) }.getOrDefault(emptyList()) else emptyList() }
        }
        val genre = async {
            h.genreFill?.let { g ->
                runCatching { Repo.catalog(Repo.cinemeta, "movie", "top", mapOf("genre" to g)) }.getOrNull()
            }.orEmpty()
        }

        val picks = curated.awaitAll().filterNotNull().shuffled(Random(day))
        // Interleave the TMDB theme lists so no single tag dominates.
        val tags = tagged.awaitAll()
        val fromTags = buildList {
            val n = tags.maxOfOrNull { it.size } ?: 0
            for (i in 0 until n) tags.forEach { l -> l.getOrNull(i)?.let { add(it) } }
        }
        // Hand-picked and tagged titles alternate, then the genre fills any space.
        val mixed = buildList {
            val n = maxOf(picks.size, fromTags.size)
            for (i in 0 until n) {
                picks.getOrNull(i)?.let { add(it) }
                fromTags.getOrNull(i)?.let { add(it) }
            }
        }
        val items = (mixed + genre.await().filter { it.rating == 0.0 || it.rating >= 6.0 }.shuffled(Random(day)))
            .distinctBy { it.id }
            .take(70)
        Repo.putHomeRow(Repo.SLOT_HOLIDAY, HomeRow("holiday", h.title, items.map { RowItem(it) }))
    }
}
