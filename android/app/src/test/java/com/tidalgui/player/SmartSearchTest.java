package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.tidalgui.player.TidalClient.Track;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SmartSearchTest {
    private static Track song(int id, String title, String artist, String album) throws Exception {
        return new Track(new JSONObject().put("id", -id).put("title", title)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)));
    }

    @Test public void libraryOrderOnlyChangesTies() throws Exception {
        Track title = song(1, "MONO", "Other", "");
        Track late = song(2, "Session", "MONO", "");
        Track early = song(3, "Listening", "MONO", "");
        assertEquals(Arrays.asList(title, early, late),
                new SmartSearch.Query("mono").select(Arrays.asList(late, title, early),
                        list -> list.sort((a, b) -> a.title.compareToIgnoreCase(b.title))));
    }

    @Test public void ranksIndexedHitsOnceAndKeepsTiesAndPinyinMatches() throws Exception {
        Track first = song(1, "ＢＬＵＥ", "", "");
        Track second = song(2, "Blúe", "", "");
        Track prefix = song(3, "Blue Moon", "", "");
        Track original = song(4, "蓝色", "", "");
        original.payload.put("orig_title", "Blue");
        Track substring = song(5, "Kind of Blue", "", "");
        Track artist = song(6, "Another song", "Blue", "");
        Track album = song(7, "Another song", "", "Blue");
        Track tag = song(8, "Song", "", "");
        tag.payload.put("genre", "Blues");
        SmartSearch.Query search = new SmartSearch.Query("  BLUE ");
        assertEquals("blue", search.indexText);
        assertEquals(Arrays.asList(first, second, prefix, original, substring, artist, album, tag),
                search.select(Arrays.asList(album, substring, artist, tag, original, prefix, first, second)));
        Track initials = song(9, "夜曲", "周杰伦", "");
        initials.payload.put("pinyin", "yequ yq zhoujielun zjl");
        SmartSearch.Query pinyin = new SmartSearch.Query("ZJL yq");
        assertEquals("zjl yq", pinyin.indexText);
        assertEquals(Collections.singletonList(initials), pinyin.select(Collections.singletonList(initials)));
    }

    @Test public void fieldIntersectionUsesOriginalNamesAndCannotSwapTitleAndArtist() throws Exception {
        Track right = song(1, "歌曲", "歌手", "专辑");
        right.payload.put("orig_title", "Hey Jude").put("orig_artist", "The Beatles")
                .put("orig_album", "Past Masters").put("year", "1968-08-26").put("genre", "Rock");
        Track wrong = song(2, "The Beatles", "Hey Jude", "Past Masters");
        wrong.payload.put("year", 1968).put("genre", "Rock");
        String query = "艺人：“The Beatles” 歌名:\"Hey Jude\" album:'Past Masters' 年份:1960-1969 流派:Rock";
        assertTrue(SmartSearch.structured(query));
        assertEquals("the beatles hey jude past masters rock", SmartSearch.keywords(query));
        List<Track> songs = new SmartSearch.Query(query).select(Arrays.asList(wrong, right));
        assertEquals(Collections.singletonList(right), songs);
        SmartSearch.Result result = SmartSearch.finish(null, query, songs);
        assertTrue(result.structured);
        assertSame(songs, result.tracks);
        assertEquals(songs, result.albums.get(0).members);
        assertEquals(songs, result.artists.get(0).members);
        assertTrue(result.playlists.isEmpty());
    }

    @Test public void datesAndYearBoundsAreInclusiveAndInvalidRangesNeverWiden() throws Exception {
        Track start = song(1, "A", "", "");
        start.payload.put("year", "2000-06-25");
        Track end = song(2, "B", "", "");
        end.payload.put("year", 2009);
        Track after = song(3, "2001", "", "");
        after.payload.put("year", 2010);
        Track unknown = song(4, "C", "2001", "");
        List<Track> all = Arrays.asList(after, unknown, start, end);
        assertEquals(Arrays.asList(start, end), new SmartSearch.Query("year:2000–2009").select(all));
        assertEquals(Collections.singletonList(start), new SmartSearch.Query("年份：2000").select(all));
        for (String invalid : Arrays.asList("年份:2010-2000", "year:200", "年份:未知", "year:")) {
            assertTrue(invalid, new SmartSearch.Query(invalid).select(all).isEmpty());
        }
    }

    @Test public void formatAndQualityUseAudioMetadataNotWordsInNames() throws Exception {
        Track high = song(1, "A", "", "");
        high.payload.put("codec", "audio/flac").put("sample_rate", 96000).put("bit_depth", 24);
        Track cd = song(2, "Hi-Res", "", "");
        cd.payload.put("codec", "flac").put("sampleRate", 44100).put("bitDepth", 16);
        Track lossy = song(3, "FLAC Hi-Res", "", "");
        lossy.payload.put("codec", "mp3").put("bitDepth", 24);
        List<Track> all = Arrays.asList(high, cd, lossy);
        SmartSearch.Query quality = new SmartSearch.Query("格式:FLAC 音质:Hi-Res");
        assertEquals("", quality.indexText);
        assertEquals(Collections.singletonList(high), quality.select(all));
        assertEquals(Arrays.asList(high, cd), new SmartSearch.Query("quality:lossless").select(all));
        assertEquals(Collections.singletonList(lossy), new SmartSearch.Query("format:mp3").select(all));
    }

    @Test public void quotesRequireAdjacentWordsWithinOneFieldAndUnknownPrefixesStayLiteral() throws Exception {
        Track joined = song(1, "Morning Sun", "", "");
        Track split = song(2, "Morning", "Sun", "");
        Track gap = song(3, "Morning and Sun", "", "");
        SmartSearch.Query phrase = new SmartSearch.Query("\"Morning Sun\"");
        assertEquals(Collections.singletonList(joined), phrase.select(Arrays.asList(split, gap, joined)));
        assertFalse(SmartSearch.structured("Bach: Sonata"));
        assertEquals("bach: sonata", SmartSearch.keywords("Bach: Sonata"));
        assertFalse(SmartSearch.structured("Guns N' Roses"));
    }

    @Test public void detailRechecksMixedKeywordsWithoutReorderingOrLeakingBetweenMirrors() throws Exception {
        Track stream = song(1, "夜曲 (Live)", "周杰伦", "十一月的萧邦");
        Track home = song(1, "夜曲", "别人", "十一月的萧邦");
        Track unrelated = song(2, "枫", "周杰伦", "十一月的萧邦");
        Track studio = song(3, "夜曲", "周杰伦", "十一月的萧邦");
        String query = "艺人:周杰伦 夜曲";
        List<Track> streamAlbum = new ArrayList<>(Arrays.asList(stream, unrelated, studio));
        SmartSearch.filter(streamAlbum, query);
        assertEquals(Arrays.asList(stream, studio), streamAlbum);
        List<Track> homeAlbum = new ArrayList<>(Collections.singletonList(home));
        SmartSearch.filter(homeAlbum, query);
        assertTrue(homeAlbum.isEmpty());
    }

    @Test public void aCreditMissingFromTheIndexCanStillMatchWithAnUnqualifiedWord() throws Exception {
        Track credit = song(1, "Blues", "Singer", "Live");
        credit.payload.put("orig_album_artist", "Dvořák").put("composer", "Composer")
                .put("pinyin", "other");
        Track wrong = song(2, "Blues", "Dvorak", "Composer");
        Track missingWord = song(3, "Song", "Other", "Live");
        missingWord.payload.put("album_artist", "Dvorak").put("composer", "Composer");
        String query = "艺人:Dvorak composer:Composer blues";
        assertFalse(LocalLibrary.mobileSearchKey(credit, false).contains("dvorak"));
        List<Track> candidates = Arrays.asList(credit, missingWord, wrong);
        List<Track> songs = new SmartSearch.Query(query).select(candidates);
        assertEquals(Collections.singletonList(credit), songs);
        List<Track> detail = new ArrayList<>(candidates);
        SmartSearch.filter(detail, query);
        assertEquals(songs, detail);
        assertEquals(Collections.singletonList(missingWord),
                new SmartSearch.Query("artist:dvorak title:song").select(candidates));
    }

    @Test public void fieldPinyinDoesNotLeakAliasesBetweenTitleArtistAndAlbum() throws Exception {
        Track song = song(1, "夜曲", "周杰伦", "范特西");
        song.payload.put("pinyin", "yequ yq zhoujielun zjl fantexi ftx");
        List<Track> tracks = Collections.singletonList(song);
        String query = "艺人:zjl 歌名:yequ album:ftx";
        assertEquals(tracks, new SmartSearch.Query(query).select(tracks));
        assertTrue(new SmartSearch.Query("艺人:yq").select(tracks).isEmpty());
        assertTrue(new SmartSearch.Query("title:ftx").select(tracks).isEmpty());
        assertEquals(tracks, new SmartSearch.Query("歌名:夜曲 zjl ftx").select(tracks));
        List<Track> detail = new ArrayList<>(tracks);
        SmartSearch.filter(detail, query);
        assertEquals(tracks, detail);
    }
}
