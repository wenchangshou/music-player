#!/usr/bin/env python3
import unittest

from library_mirror import LibraryMirror, display_performer


SEASONS = [
    "I. Allegro", "II. Largo", "III. Allegro pastorale",
    "I. Allegro non molto", "II. Adagio - Presto", "III. Presto",
    "I. Allegro", "II. Adagio molto", "III. Allegro",
    "I. Allegro non molto", "II. Largo", "III. Allegro",
    "I. Allegro - Capriccio", "II. Largo - Presto - Adagio", "III. Allegro - Capriccio",
]


def seasons_tracks(reverse=False):
    order = list(enumerate(SEASONS, start=1))
    if reverse:
        order = list(reversed(order))
    tracks = []
    for number, title in order:
        tracks.append({
            "id": -number,
            "title": title,
            "artist": "Chloe Chua",
            "album": "Vivaldi: The Four Seasons",
            "albumArtist": "Chloe Chua",
            "composer": "Antonio Vivaldi",
            "duration": 180,
            "trackNumber": number,
            "discNumber": 1,
            "classical": True,
        })
    return tracks


class ClassicalGroupingTest(unittest.TestCase):
    def catalogue(self, tracks):
        mirror = LibraryMirror(":memory:")
        mirror.sync("m7", "v3:1", tracks)
        result = mirror.query_classical("m7", {"tab": "works"})
        self.assertIsNotNone(result)
        return result["works"]

    def test_vivaldi_movement_titles_become_five_works(self):
        works = self.catalogue(seasons_tracks(reverse=True))
        titles = [work["title"] for work in works]
        self.assertEqual(len(works), 5, titles)
        for title in titles:
            self.assertFalse(title.startswith(("I.", "II.", "III.")), title)
        spring = next(work for work in works if work["title"] == "《四季·春》RV 269")
        self.assertEqual(spring["movementCount"], 3)
        self.assertEqual(
            [track["title"] for track in spring["primaryTracks"]],
            ["I. Allegro", "II. Largo", "III. Allegro pastorale"],
        )
        self.assertEqual(
            [track["movementLabel"] for track in spring["primaryTracks"]],
            ["快板", "广板", "田园快板"],
        )
        self.assertEqual(next(work["movementCount"] for work in works if "随想" in work["title"]), 3)
        self.assertTrue(any(work["title"] == "《四季·夏》RV 315" for work in works))
        self.assertTrue(any(work["title"] == "《四季·秋》RV 293" for work in works))
        self.assertTrue(any(work["title"] == "《四季·冬》RV 297" for work in works))

    def test_movement_only_symphony_uses_album_title(self):
        titles = ["I. Allegro con brio", "II. Andante con moto", "III. Scherzo. Allegro", "IV. Allegro"]
        tracks = []
        for number, title in enumerate(titles, start=1):
            tracks.append({
                "id": -number,
                "title": title,
                "artist": "Herbert von Karajan",
                "album": "Symphony No. 5 in C minor, Op. 67",
                "albumArtist": "Ludwig van Beethoven",
                "composer": "Ludwig van Beethoven",
                "duration": 400,
                "trackNumber": number,
                "discNumber": 1,
                "classical": True,
            })
        works = self.catalogue(tracks)
        self.assertEqual(len(works), 1)
        self.assertEqual(works[0]["title"], "《交响曲》第5首 c小调 Op. 67")
        self.assertEqual(works[0]["movementCount"], 4)

    def test_explicit_work_tag_still_wins(self):
        tracks = []
        for number, movement in enumerate(["I. Allegro con brio", "II. Andante con moto"], start=1):
            tracks.append({
                "id": -number,
                "title": movement,
                "work": "Symphony No. 5, Op. 67",
                "part": movement,
                "artist": "Carlos Kleiber",
                "album": "Symphonies Nos. 5 & 7",
                "composer": "贝多芬",
                "duration": 400,
                "trackNumber": number,
                "discNumber": 1,
                "classical": True,
            })
        works = self.catalogue(tracks)
        self.assertEqual(len(works), 1)
        self.assertEqual(works[0]["title"], "《交响曲》第5首 Op. 67")
        self.assertEqual(works[0]["movementCount"], 2)

    def test_rondos_stay_separate_and_requiem_joins(self):
        tracks = [
            self._track(-1, "Rondo in B-Flat Major, K. 269", "Mozart: Violin Concertos", 3, 4),
            self._track(-2, "Rondo in C Major, K. 373", "Mozart: Violin Concertos", 3, 5),
            self._track(-3, "Requiem (Introitus)", "Mozart : Requiem KV 626", 1, 1),
            self._track(-4, "Mozart: Requiem, K. 626 (Ed. Beyer): II. Kyrie", "Mozart : Requiem KV 626", 1, 2),
            self._track(-5, "Mozart: Requiem, K. 626 (Ed. Beyer): IIIa. Dies irae", "Mozart : Requiem KV 626", 1, 3),
        ]
        for track, artist in zip(tracks[2:], (
            "Academy of St Martin in the Fields Chorus",
            "Ileana Cotrubas",
            "Academy of St. Martin in the Fields",
        )):
            track["artist"] = artist
            track["albumArtist"] = artist
        works = self.catalogue(tracks)
        titles = [work["title"] for work in works]
        self.assertFalse(any(title == "Violin Concertos" or title == "Mozart" for title in titles), titles)
        self.assertEqual(len(works), 3, titles)
        requiem = next(work for work in works if "626" in work["title"])
        self.assertEqual(requiem["movementCount"], 3)
        self.assertEqual(requiem["versionCount"], 1)
        self.assertTrue(any("269" in work["title"] for work in works))
        self.assertTrue(any("373" in work["title"] for work in works))

    def test_unnumbered_dance_cycles_split_when_the_opening_returns(self):
        cycle = [
            "I. Prélude", "Allemande", "Courante", "Sarabande", "Menuet 1 and 2", "Gigue",
            "Prelude", "Allemande", "Courante", "Sarabande", "Bourée 1 and 2", "Gigue",
        ]
        tracks = [
            self._track(-number, title, "Johann Sebastian Bach : Suites for Solo Cello", 1, number)
            for number, title in enumerate(cycle, start=1)
        ]
        for track in tracks:
            track["composer"] = "Johann Sebastian Bach"
            track["artist"] = "Janos Starker"
            track["albumArtist"] = "Janos Starker"
        works = self.catalogue(tracks)
        titles = [work["title"] for work in works]
        self.assertEqual(len(works), 2, titles)
        self.assertEqual(
            titles,
            ["《无伴奏大提琴组曲》第1部", "《无伴奏大提琴组曲》第2部"],
        )
        self.assertTrue(all(work["movementCount"] == 6 for work in works), titles)
        self.assertEqual(
            [track["movementLabel"] for track in works[0]["primaryTracks"]],
            ["前奏曲", "阿勒曼德", "库朗特", "萨拉班德", "小步舞曲 I 与 II", "吉格"],
        )
        self.assertEqual(
            [track["title"] for track in works[0]["primaryTracks"]],
            cycle[:6],
        )

        bare = [
            self._track(-1, "Prelude", "Preludes", 1, 1),
            self._track(-2, "Prelude", "Preludes", 1, 2),
        ]
        together = self.catalogue(bare)
        self.assertEqual(len(together), 1)
        self.assertEqual(together[0]["movementCount"], 2)

    def test_numbered_pieces_stay_separate_and_repeat_performances_split(self):
        nocturnes = [
            self._track(-1, "Nocturnes, Op. 27: No. 1 in C-Sharp Minor", "Chopin: The Complete Nocturnes", 1, 1),
            self._track(-2, "Nocturnes, Op. 27: No. 2 in D-Flat Major", "Chopin: The Complete Nocturnes", 1, 2),
        ]
        for track in nocturnes:
            track["composer"] = "Frédéric Chopin"
        works = self.catalogue(nocturnes)
        self.assertEqual(len(works), 2, [work["title"] for work in works])

        fields = []
        for number in range(1, 4):
            fields.append(self._track(
                -number,
                f"Field: Nocturne No. {number} in C Minor, H. {23 + number}",
                "Field: Complete Nocturnes",
                1,
                number,
            ))
        for track in fields:
            track["composer"] = "John Field"
            track["artist"] = "Alice Sara Ott"
        separate = self.catalogue(fields)
        self.assertEqual(len(separate), 3, [work["title"] for work in separate])

        goldberg = []
        sequence = [
            ("Aria", ""),
            ("Variation 1 a 1 Clav. (1955 Version)", "1955"),
            ("Aria da capo (1955 Version)", "1955"),
            ("Aria", ""),
            ("Variation 1 a 1 Clav. (1981 Version)", "1981"),
            ("Aria da capo (1981 Version)", "1981"),
        ]
        for number, (title, _version) in enumerate(sequence, start=1):
            track = self._track(-number, title, "Bach: Goldberg Variations, BWV 988", 1, number)
            track["composer"] = "Glenn Gould"
            track["artist"] = "Glenn Gould"
            track["albumArtist"] = "Glenn Gould"
            goldberg.append(track)
        played = self.catalogue(goldberg)
        self.assertEqual(len(played), 1, [work["title"] for work in played])
        self.assertEqual(played[0]["title"], "《哥德堡变奏曲》BWV 988")
        self.assertEqual(played[0]["versionCount"], 2)
        self.assertEqual(played[0]["movementCount"], 3)
        self.assertIn("巴赫", played[0]["composer"])

    def test_mass_sections_opera_acts_and_continued_discs_stay_one_work(self):
        mass = [
            self._track(-1, "Kyrie", "Beethoven: Missa solemnis, Op. 123", 1, 1),
            self._track(-2, "Gloria", "Beethoven: Missa solemnis, Op. 123", 1, 2),
            self._track(-3, "Credo", "Beethoven: Missa solemnis, Op. 123", 1, 3),
        ]
        for track in mass:
            track["composer"] = "Ludwig van Beethoven"
            track["artist"] = "Gundula Janowitz"
            track["albumArtist"] = "Gundula Janowitz"
        joined = self.catalogue(mass)
        self.assertEqual(len(joined), 1, [work["title"] for work in joined])
        self.assertIn("123", joined[0]["title"])
        self.assertEqual(joined[0]["movementCount"], 3)

        opera = [
            self._track(-1, "Puccini: Turandot, Act II: In questa reggia", "Puccini: Turandot", 1, 1),
            self._track(-2, "Puccini: Turandot, Act III: Nessun dorma", "Puccini: Turandot", 1, 2),
        ]
        for track in opera:
            track["composer"] = "Giacomo Puccini"
            track["artist"] = "Luciano Pavarotti"
        one_opera = self.catalogue(opera)
        self.assertEqual(len(one_opera), 1, [work["title"] for work in one_opera])
        self.assertEqual(one_opera[0]["movementCount"], 2)

        symphony = [
            self._track(-1, "I. Allegro", "Symphony No. 2", 1, 1),
            self._track(-2, "II. Andante", "Symphony No. 2", 1, 2),
            self._track(-3, "III. Scherzo", "Symphony No. 2", 2, 1),
            self._track(-4, "IV. Finale", "Symphony No. 2", 2, 2),
        ]
        for track in symphony:
            track["composer"] = "Gustav Mahler"
        continued = self.catalogue(symphony)
        self.assertEqual(len(continued), 1, [work["title"] for work in continued])
        self.assertEqual(continued[0]["movementCount"], 4)

    def test_prelude_with_its_own_catalogue_is_not_the_whole_book(self):
        tracks = [
            self._track(
                -1,
                "J.S. Bach: The Well-Tempered Clavier, Book 1: Prelude & Fugue No. 1 in C Major, BWV 846",
                "Bach: Partitas & The Well Tempered Clavier",
                1,
                1,
            ),
            self._track(
                -2,
                "J.S. Bach: The Well-Tempered Clavier, Book 1: Prelude & Fugue No. 2 in C Minor, BWV 847",
                "Bach: Partitas & The Well Tempered Clavier",
                1,
                2,
            ),
            self._track(
                -3,
                "J.S. Bach: Partita No. 1 in B-Flat Major, BWV 825: I. Praeludium",
                "Bach: Partitas & The Well Tempered Clavier",
                1,
                3,
            ),
            self._track(
                -4,
                "J.S. Bach: Partita No. 1 in B-Flat Major, BWV 825: II. Allemande",
                "Bach: Partitas & The Well Tempered Clavier",
                1,
                4,
            ),
        ]
        for track in tracks:
            track["composer"] = "Johann Sebastian Bach"
        works = self.catalogue(tracks)
        titles = [work["title"] for work in works]
        self.assertEqual(len(works), 3, titles)
        self.assertTrue(any("BWV 846" in title for title in titles), titles)
        self.assertTrue(any("BWV 847" in title for title in titles), titles)
        partita = next(work for work in works if "825" in work["title"])
        self.assertEqual(partita["movementCount"], 2)

    def test_unlabeled_second_cycle_and_bare_partner_and_piece_numbers(self):
        goldberg = []
        sequence = [
            "Aria",
            "Variation 1 a 1 Clav. (1955 Version)",
            "Variation 30. Quodlibet. a 1 Clav. (1955 Version)",
            "Aria da capo (1955 Version)",
            "Aria",
            "Variatio 1. a 1 Clav.",
            "Variatio 30. Quodlibet. a 1 Clav.",
            "Aria da capo",
        ]
        for number, title in enumerate(sequence, start=1):
            track = self._track(-number, title, "Bach: Goldberg Variations, BWV 988", 1, number)
            track["composer"] = "Glenn Gould"
            track["artist"] = "Glenn Gould"
            track["albumArtist"] = "Glenn Gould"
            goldberg.append(track)
        played = self.catalogue(goldberg)
        self.assertEqual(len(played), 1, [work["title"] for work in played])
        self.assertEqual(played[0]["versionCount"], 2)
        self.assertEqual(played[0]["movementCount"], 4)

        book = [
            self._track(-1, "Prelude No. 1 in C Major, BWV 846", "The Well-Tempered Clavier, BWV 846-893", 1, 1),
            self._track(-2, "Fugue No. 1 in C Major, BWV 846", "The Well-Tempered Clavier, BWV 846-893", 1, 2),
            self._track(-3, "Prelude", "The Well-Tempered Clavier, BWV 846-893", 1, 3),
            self._track(-4, "Fugue No. 2 in C Minor, BWV 847", "The Well-Tempered Clavier, BWV 846-893", 1, 4),
        ]
        for track in book:
            track["composer"] = "Johann Sebastian Bach"
        preludes = self.catalogue(book)
        titles = [work["title"] for work in preludes]
        self.assertEqual(len(preludes), 2, titles)
        self.assertTrue(all("846-893" not in title for title in titles), titles)
        second = next(work for work in preludes if "847" in work["title"])
        self.assertEqual(second["movementCount"], 2)

        pieces = [
            self._track(-1, "No. 1 in B-Flat Minor", "Chopin: Nocturnes", 1, 1),
            self._track(-2, "No. 2 in E-Flat Major. Andante", "Chopin: Nocturnes", 1, 2),
            self._track(-3, "No. 1 in F Major", "Chopin: Nocturnes", 1, 3),
        ]
        for track in pieces:
            track["composer"] = "Frédéric Chopin"
        nocturnes = self.catalogue(pieces)
        self.assertEqual(len(nocturnes), 3, [work["title"] for work in nocturnes])

    def test_release_titles_join_the_work_they_belong_to(self):
        lovers = [
            self._track(-1, "Butterfly Lovers Violin Concerto: I. Adagio cantabile", "Butterfly Lovers Concerto & Paganini", 1, 1),
            self._track(-2, "Butterfly Lovers Violin Concerto: II. Allegro", "Butterfly Lovers Concerto & Paganini", 1, 2),
            self._track(-3, "Violin Concerto No. 1 in D Major, Op. 6: I. Allegro maestoso", "Butterfly Lovers Concerto & Paganini", 1, 3),
        ]
        for track in lovers:
            track["composer"] = "Chen Gang、He Zhanhao"
        works = self.catalogue(lovers)
        titles = [work["title"] for work in works]
        self.assertIn("《梁祝》", titles, titles)
        self.assertTrue(any("Op. 6" in title for title in titles), titles)
        self.assertEqual(next(work["movementCount"] for work in works if work["title"] == "《梁祝》"), 2)

        mass = [
            self._track(-1, "Kyrie : Kyrie eleison (I)", "Beethoven : Missa Solemnis, Op.123", 1, 1),
            self._track(-2, "Gloria : Quoniam tu solus sanctus", "Beethoven : Missa Solemnis, Op.123", 1, 2),
            self._track(-3, "Agnus Dei : Allegro assai - Presto", "Beethoven : Missa Solemnis, Op.123", 1, 3),
        ]
        for track in mass:
            track["composer"] = "Ludwig van Beethoven"
        joined = self.catalogue(mass)
        self.assertEqual(len(joined), 1, [work["title"] for work in joined])
        self.assertIn("庄严弥撒", joined[0]["title"])
        self.assertEqual(joined[0]["movementCount"], 3)

        ring = [
            self._track(-1, "Das Rheingold, WWV 86A: Vorspiel", "Wagner: Das Rheingold", 1, 1),
            self._track(-2, 'Das Rheingold, WWV 86A / Scene I: "Weia! Waga!"', "Wagner: Das Rheingold", 1, 2),
        ]
        for track in ring:
            track["composer"] = "Richard Wagner"
        opera = self.catalogue(ring)
        self.assertEqual(len(opera), 1, [work["title"] for work in opera])
        self.assertIn("莱茵的黄金", opera[0]["title"])
        self.assertEqual(opera[0]["movementCount"], 2)

    def test_credit_prefix_and_single_work_album_cues(self):
        pieces = [
            self._track(-1, "Einaudi: Una Mattina", "Una Mattina", 1, 1),
            self._track(-2, "Einaudi: Nuvole Bianche", "Una Mattina", 1, 2),
        ]
        for track in pieces:
            track["composer"] = "Ludovico Einaudi"
            track["albumArtist"] = "Ludovico Einaudi"
        separate = self.catalogue(pieces)
        self.assertEqual(len(separate), 2, [work["title"] for work in separate])
        self.assertTrue(all("Einaudi" not in work["title"] for work in separate))

        ninth = [
            self._track(-1, "Andante comodo", "Mahler: Symphony No. 9", 1, 1),
            self._track(-2, "(Clarinets) (Live at Philharmonie, Berlin, 1982)", "Mahler: Symphony No. 9", 2, 5),
            self._track(-3, "L'istesso tempo (I)", "Mahler: Symphony No. 9", 2, 2),
            self._track(-4, "Adagissimo", "Mahler: Symphony No. 9", 2, 15),
        ]
        for track in ninth:
            track["composer"] = "Gustav Mahler"
        symphony = self.catalogue(ninth)
        self.assertEqual(len(symphony), 1, [work["title"] for work in symphony])
        self.assertIn("第9首", symphony[0]["title"])
        self.assertEqual(symphony[0]["movementCount"], 4)

        fantastique = [
            self._track(-1, "I. Largo", "Symphonie Fantastique, Op. 14", 1, 1),
            self._track(-2, "Scene in the Fields", "Symphonie Fantastique, Op. 14", 1, 8),
            self._track(-3, "Scene in the Fields (concl)", "Symphonie Fantastique, Op. 14", 1, 9),
        ]
        for track in fantastique:
            track["composer"] = "Hector Berlioz"
        one = self.catalogue(fantastique)
        self.assertEqual(len(one), 1, [work["title"] for work in one])
        self.assertIn("幻想交响曲", one[0]["title"])
        self.assertEqual(one[0]["movementCount"], 3)

        seasons = [
            self._track(-index, f"Richter: {name}", "The New Four Seasons - Vivaldi Recomposed", 1, index)
            for index, name in enumerate(("Spring 1", "Spring 2", "Summer 1", "Winter 3"), start=1)
        ]
        for track in seasons:
            track["composer"] = "Max Richter"
            track["albumArtist"] = "Max Richter"
        cycle = self.catalogue(seasons)
        self.assertEqual(len(cycle), 1, [work["title"] for work in cycle])
        self.assertEqual(cycle[0]["movementCount"], 4)

        recorded = [
            self._track(-1, "Symphony No. 1 in C Major, Op. 21: I. Adagio", "Beethoven: 9 Symphonies", 1, 1),
            self._track(-2, "Symphony No. 1 in C Major, Op. 21: I. Adagio (Recorded 1977)", "Beethoven: 9 Symphonies", 1, 1),
        ]
        for track in recorded:
            track["composer"] = "Ludwig van Beethoven"
        versions = self.catalogue(recorded)
        self.assertEqual(len(versions), 1, [work["title"] for work in versions])
        self.assertEqual(versions[0]["versionCount"], 2)

        quartet = [
            self._track(-1, "Quasi Una Fantasia: String Quartet No. 2, Op.64--l. Largo", "A Nonesuch Retrospective", 3, 2),
            self._track(-2, "Quasi Una Fantasia: String Quartet No. 2, Op.64--ll. Deciso", "A Nonesuch Retrospective", 3, 3),
        ]
        for track in quartet:
            track["composer"] = "Henryk Gorecki"
        joined = self.catalogue(quartet)
        self.assertEqual(len(joined), 1, [work["title"] for work in joined])
        self.assertEqual(joined[0]["movementCount"], 2)

        songs = [
            self._track(-1, "Street Song I", "Grace: The Music of Michael Tilson Thomas", 1, 3),
            self._track(-2, "Street Song II", "Grace: The Music of Michael Tilson Thomas", 1, 4),
            self._track(-3, "Street Song III", "Grace: The Music of Michael Tilson Thomas", 1, 5),
        ]
        street = self.catalogue(songs)
        self.assertEqual(len(street), 1, [work["title"] for work in street])
        self.assertEqual(street[0]["movementCount"], 3)

    def test_collection_album_keeps_the_composer_named_before_the_colon(self):
        movements = [
            "I. Un poco sostenuto", "II. Andante sostenuto",
            "III. Un poco allegretto", "IV. Adagio",
            "I. Allegro non troppo", "II. Adagio non troppo",
            "III. Allegretto grazioso", "IV. Allegro con spirito",
        ]
        tracks = []
        for index, title in enumerate(movements, start=1):
            tracks.append({
                "id": -index,
                "title": title,
                "artist": "Herbert von Karajan",
                "album": "Brahms : The Four Symphonies",
                "albumArtist": "Herbert von Karajan",
                "composer": "",
                "duration": 180,
                "trackNumber": index,
                "discNumber": 1,
                "classical": True,
            })
        works = self.catalogue(tracks)
        self.assertEqual(len(works), 2, [work["title"] for work in works])
        self.assertTrue(all(work["composer"].startswith("勃拉姆斯") for work in works),
                        [work["composer"] for work in works])
        titles = " ".join(work["title"] for work in works)
        self.assertIn("Op. 68", titles)
        self.assertIn("Op. 73", titles)

    def test_brook_scene_stays_beethoven_and_checked_boxes_use_the_release(self):
        pastoral = {
            "id": -1,
            "title": 'Beethoven: Symphony No. 6 in F Major, Op. 68 "Pastoral": II. Szene am Bach. Andante molto mosso',
            "artist": "Berliner Philharmoniker",
            "album": "Beethoven: 9 Symphonies",
            "albumArtist": "Berliner Philharmoniker",
            "composer": "Ludwig van Beethoven",
            "duration": 180,
            "trackNumber": 6,
            "discNumber": 3,
            "classical": True,
        }
        played = self.catalogue([pastoral])
        self.assertIn("贝多芬", played[0]["composer"])
        self.assertIn("田园", played[0]["title"])
        self.assertNotIn("巴赫", played[0]["composer"])

        cycle = []
        for number, title in enumerate([
            "1. Adagio molto - Allegro con brio (SACD Stereo)",
            "2. Andante cantabile con moto (SACD Stereo)",
            "3. Menuetto (Allegro molto e vivace) (SACD Stereo)",
            "4. Finale (Adagio - Allegro molto e vivace) (SACD Stereo)",
        ], start=1):
            cycle.append(self._bare(-number, title, "Beethoven : 9 Symphonies (1963)", 1, number))
        cycle.append(self._bare(-5, "2. Szene am Bach: (Andante molto mosso) (SACD Stereo)",
                                 "Beethoven : 9 Symphonies (1963)", 3, 6))
        cycle.append(self._bare(-6, '4. Presto - "O Freunde nicht diese Töne" (SACD Stereo)',
                                 "Beethoven : 9 Symphonies (1963)", 5, 5, "Gundula Janowitz"))
        works = self.catalogue(cycle)
        titles = sorted(work["title"] for work in works)
        self.assertEqual(len(works), 3, titles)
        self.assertTrue(all("贝多芬" in work["composer"] for work in works), [work["composer"] for work in works])
        joined = " ".join(titles)
        self.assertIn("Op. 21", joined)
        self.assertIn("Op. 68", joined)
        self.assertIn("Op. 125", joined)
        ninth = next(work for work in works if "125" in work["title"])
        self.assertIn("卡拉扬", ninth["performerLine"])
        self.assertIn("Herbert von Karajan", ninth["performerLine"])
        self.assertIn("柏林爱乐乐团", ninth["performerLine"])
        self.assertIn("Berliner Philharmoniker", ninth["performerLine"])
        self.assertIn("雅诺维茨", ninth["performerLine"])
        self.assertIn("维也纳歌唱协会", ninth["performerLine"])
        self.assertIn("柏林爱乐乐团", self.catalogue(cycle[:1])[0]["performerLine"])
        self.assertEqual(display_performer("Ziyu He"), "何子毓 · Ziyu He")
        self.assertEqual(display_performer("Ng Pei-Sian"), "吴沛轩 · Ng Pei-Sian")
        self.assertEqual(display_performer("Jin Ta"), "金塔 · Jin Ta")
        joined = display_performer("Ernest Ansermet, Orchestre de la Suisse Romande")
        self.assertIn("安塞美 · Ernest Ansermet", joined)
        self.assertIn("瑞士罗曼德乐团 · Orchestre de la Suisse Romande", joined)

        shostakovich = [
            self._bare(-index, title, 'Shostakovich: Symphonies Nos. 5, 8 & 9; Suite From "Hamlet"', 1, index)
            for index, title in enumerate([
                "I. Allegro (Live)", "II. Moderato (Live)", "III. Presto - (Live)",
                "IV. Largo - (Live)", "V. Allegretto (Live)",
            ], start=1)
        ]
        ninth = self.catalogue(shostakovich)
        self.assertEqual(len(ninth), 1, [work["title"] for work in ninth])
        self.assertIn("第9首", ninth[0]["title"])
        self.assertIn("Op. 70", ninth[0]["title"])

        winter = self._bare(-1, "I. Dreams of a Winter Journey (Allegro tranquillo)",
                             "Tchaikovsky : Symphonies No. 1-6", 1, 1)
        italian = self._bare(-2, "Andante un poco rubato", "Tchaikovsky : Symphonies No. 1-6", 1, 27)
        extra = self.catalogue([winter, italian])
        extra_titles = " ".join(work["title"] for work in extra)
        self.assertIn("Op. 13", extra_titles)
        self.assertIn("Op. 45", extra_titles)
        self.assertIn("意大利随想曲", extra_titles)

        ondine = self._bare(-1, "1. Ondine", "Ravel: Piano Concerto in G, Gaspard de la Nuit, Sonatine", 1, 4)
        ondine["composer"] = "Maurice Ravel"
        kept = self.catalogue([ondine])
        self.assertNotIn("第1部", kept[0]["title"])

    @staticmethod
    def _bare(track_id, title, album, disc, number, artist="Herbert von Karajan"):
        return {
            "id": track_id,
            "title": title,
            "artist": artist,
            "album": album,
            "albumArtist": artist,
            "composer": "",
            "duration": 180,
            "trackNumber": number,
            "discNumber": disc,
            "classical": True,
        }

    @staticmethod
    def _track(track_id, title, album, disc, number):
        return {
            "id": track_id,
            "title": title,
            "artist": "Chloe Chua",
            "album": album,
            "albumArtist": "Chloe Chua",
            "composer": "Wolfgang Amadeus Mozart",
            "duration": 180,
            "trackNumber": number,
            "discNumber": disc,
            "classical": True,
        }


if __name__ == "__main__":
    unittest.main()
