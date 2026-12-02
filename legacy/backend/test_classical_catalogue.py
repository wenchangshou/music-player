#!/usr/bin/env python3
import unittest

from classical_catalogue import display_movement, display_work
from library_mirror import LibraryMirror


class CatalogueTitleTest(unittest.TestCase):
    def test_known_works_and_structural_titles(self):
        cases = {
            ("bach", "Goldberg Variations, BWV 988"): "《哥德堡变奏曲》BWV 988",
            ("bach", "Mass in B Minor, BWV 232"): "《b小调弥撒》BWV 232",
            ("bach", "The Well-Tempered Clavier, Book 1"): "《平均律键盘曲集》第一册",
            ("bach", "The Well-Tempered Clavier, Book 2"): "《平均律键盘曲集》第二册",
            ("bach", "Partita No. 1 in B-Flat Major, BWV 825"): "《帕蒂塔》第1首 降B大调 BWV 825",
            ("bach", "Partita No. 2 in C Minor, BWV 826"): "《帕蒂塔》第2首 c小调 BWV 826",
            ("bach", "Partita No. 6 in E Minor, BWV 830"): "《帕蒂塔》第6首 e小调 BWV 830",
            ("bach", "Cello Suite No. 1 in G Major, BWV 1007"): "《无伴奏大提琴组曲》第1首 G大调 BWV 1007",
            ("bach", "Unaccompanied Cello Suite No. 6 in D Major, BWV 1012"): "《无伴奏大提琴组曲》第6首 D大调 BWV 1012",
            ("bach", "Suites for Solo Cello · 第1部"): "《无伴奏大提琴组曲》第1部",
            ("bach", "Brandenburg Concerto No. 3 in G Major, BWV 1048"): "《勃兰登堡协奏曲》第3首 G大调 BWV 1048",
            ("mozart", "Violin Concerto No. 3 in G Major, K. 216"): "《小提琴协奏曲》第3首 G大调 K. 216",
            ("mozart", "Rondo in B-Flat Major, K. 269"): "《回旋曲》降B大调 K. 269",
            ("mozart", "Requiem KV 626"): "《安魂曲》K. 626",
            ("mozart", "Sinfonia Concertante for Violin, Viola & Orchestra in E-Flat Major, K. 364"): "《小提琴与中提琴交响协奏曲》降E大调 K. 364",
            ("mozart", "Adagio for Violin and Orchestra in E Major, K. 261"): "《小提琴柔板》E大调 K. 261",
            ("vivaldi", "春 · La Primavera, RV 269"): "《四季·春》RV 269",
            ("beethoven", "Symphony No. 5 in C minor, Op. 67"): "《交响曲》第5首 c小调 Op. 67",
            ("chen-gang", "Butterfly Lovers Violin Concerto"): "《梁祝》",
            ("beethoven", "Missa Solemnis, Op.123"): "《庄严弥撒》Op. 123",
            ("wagner", "Das Rheingold, WWV 86A"): "《莱茵的黄金》WWV 86A",
            ("chopin", "12 Études, Op. 10: No. 1 in C Major"): "《练习曲》第1首 C大调 Op. 10",
            ("chopin", "Nocturnes, Op. 27: No. 1 in C-Sharp Minor"): "《夜曲》第1首 升c小调 Op. 27",
        }
        for (composer, source), expected in cases.items():
            self.assertEqual(display_work(composer, source), expected, source)

    def test_movement_names_keep_unknown_wording(self):
        self.assertEqual(display_movement("I. Prélude"), "前奏曲")
        self.assertEqual(display_movement("Menuet 1 and 2"), "小步舞曲 I 与 II")
        self.assertEqual(display_movement("Bourée 1 and 2"), "布列 I 与 II")
        self.assertEqual(display_movement("V. Menuets I & II"), "小步舞曲 I 与 II")
        self.assertEqual(display_movement("V. Bourrées I & II"), "布列 I 与 II")
        self.assertEqual(display_movement("V. Gavottes I & II"), "加沃特 I 与 II")
        self.assertEqual(display_movement("Gavotte I and II"), "加沃特 I 与 II")
        self.assertEqual(display_movement("II. Adagio - Presto"), "柔板 - 急板")
        self.assertEqual(display_movement("I. Allegro non molto"), "不太快的快板")
        self.assertEqual(display_movement("Prelude & Fugue No. 1 in C Major, BWV 846"), "前奏曲与赋格第1首 C大调 BWV 846")
        self.assertEqual(display_movement("Variation 25"), "变奏 25")
        self.assertEqual(display_movement("Aria da capo"), "咏叹调（返始）")
        self.assertEqual(display_movement("Some Untranslated Remark"), "Some Untranslated Remark")

    def test_search_still_finds_the_original_description(self):
        mirror = LibraryMirror(":memory:")
        mirror.sync("m7", "v3:1", [{
            "id": -1,
            "title": "Goldberg Variations, BWV 988: Aria",
            "artist": "Glenn Gould",
            "album": "Goldberg Variations",
            "albumArtist": "Glenn Gould",
            "composer": "Johann Sebastian Bach",
            "duration": 120,
            "trackNumber": 1,
            "discNumber": 1,
            "classical": True,
        }])
        chinese = mirror.query_classical("m7", {"tab": "works", "query": "哥德堡"})
        english = mirror.query_classical("m7", {"tab": "works", "query": "goldberg"})
        self.assertEqual(chinese["works"][0]["title"], "《哥德堡变奏曲》BWV 988")
        self.assertEqual(english["works"][0]["key"], chinese["works"][0]["key"])
        self.assertEqual(chinese["works"][0]["primaryTracks"][0]["title"], "Goldberg Variations, BWV 988: Aria")
        self.assertEqual(chinese["works"][0]["primaryTracks"][0]["movementLabel"], "咏叹调")

    def test_classical_albums_tab_and_detail(self):
        mirror = LibraryMirror(":memory:")
        mirror.sync("m7", "v3:2", [
            {
                "id": -11,
                "title": "Symphony No. 5 in C minor, Op. 67: I. Allegro con brio",
                "artist": "Wiener Philharmoniker",
                "album": "Beethoven: Symphonies Nos. 5 & 7",
                "albumArtist": "Carlos Kleiber",
                "composer": "Ludwig van Beethoven",
                "conductor": "Carlos Kleiber",
                "year": "1975",
                "audioBadge": "24-bit / 96 kHz",
                "duration": 445,
                "trackNumber": 1,
                "discNumber": 1,
                "classical": True,
            },
            {
                "id": -12,
                "title": "Symphony No. 7 in A major, Op. 92: II. Allegretto",
                "artist": "Wiener Philharmoniker",
                "album": "Beethoven: Symphonies Nos. 5 & 7",
                "albumArtist": "Carlos Kleiber",
                "composer": "Ludwig van Beethoven",
                "conductor": "Carlos Kleiber",
                "year": "1975",
                "audioBadge": "24-bit / 96 kHz",
                "duration": 512,
                "trackNumber": 6,
                "discNumber": 1,
                "classical": True,
            },
        ])
        res = mirror.query_classical("m7", {"tab": "albums"})
        self.assertEqual(res["stats"]["albums"], 1)
        self.assertEqual(len(res["albums"]), 1)
        alb = res["albums"][0]
        self.assertEqual(alb["title"], "Beethoven: Symphonies Nos. 5 & 7")
        self.assertEqual(alb["composer"], "贝多芬")
        self.assertEqual(alb["composerKey"], "beethoven")
        self.assertEqual(alb["workCount"], 2)
        self.assertEqual(alb["trackCount"], 2)

        detail = mirror.query_classical("m7", {"albumKey": alb["key"]})
        self.assertEqual(detail["title"], "Beethoven: Symphonies Nos. 5 & 7")
        self.assertEqual(detail["workCount"], 2)
        self.assertEqual(len(detail["tracks"]), 2)
        self.assertTrue(detail["tracks"][0].get("workTitle"))
        self.assertTrue(detail["tracks"][0].get("workKey"))
        self.assertTrue(detail["tracks"][0].get("movementLabel"))

        by_title = mirror.query_classical("m7", {"albumKey": "Beethoven: Symphonies Nos. 5 & 7"})
        self.assertEqual(by_title["key"], alb["key"])
        self.assertEqual(len(by_title["tracks"]), 2)


if __name__ == "__main__":
    unittest.main()
