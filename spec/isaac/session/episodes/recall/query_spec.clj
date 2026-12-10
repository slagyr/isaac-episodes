(ns isaac.session.episodes.recall.query-spec
  (:require
    [isaac.session.episodes.store :as store]
    [clojure.edn :as edn]
    [isaac.session.episodes.recall.score :as score]
    [isaac.session.episodes.recall.embedding :as embedding]
    [clojure.string :as str]
    [isaac.foundation.fs :as fs]
    [isaac.session.episodes.recall.index :as index]
    [isaac.session.episodes.recall.query :as sut]
    [speclj.core :refer [before describe it should should-be-nil should= with]]))

(def ^:private root "/tmp-recall-query")

(defn- write-closed! [fs* crew episode-id scenes]
  (store/write-episode!
    fs* root
    {:id         episode-id
     :crew       crew
     :status     :closed
     :scene-ids  (mapv :id scenes)
     :started-at (:started-at (first scenes))
     :ended-at   (:ended-at (last scenes))}
    scenes))

(def ^:private cfg
  {:episodes {:embedding {:api "grover" :model "mini-embed"}}})

;; Reference for the pre-index search path: read actual scenes and rebuild the
;; lexical corpus for every query. Never read :scenes/:df from the new index.
(defn- scene-based-recall [fs* root crew query-text cfg {:keys [now weights half-life top] :as opts}]
  (let [rows (index/read-index fs* root crew)
        scenes (into {} (for [ep (store/list-episodes fs* root crew)
                               scene (store/list-scenes fs* root crew (:id ep))]
                           [(:id scene) (assoc scene :episode-id (:id ep))]))
        model (get-in cfg [:episodes :embedding :model])
        grouped (group-by :scene-id (filter #(= model (:model %)) rows))
        tokensets (into {} (map (fn [[id scene]]
                                  [id (score/token-set (str (:gist scene) " " (:text scene)))]) scenes))
        df (score/document-frequency (vals tokensets) (score/tokenize query-text))
        qvec (score/normalize-vector (first (:vectors (embedding/embed-texts cfg [query-text]))))
        w (score/resolve-weights cfg weights)
        hl (or half-life (get-in cfg [:episodes :recall :half-life]) 30.0)
        hits (for [[id scene] scenes
                   :let [kind-rows (get grouped id)
                         by-kind (into {} (map (juxt :kind identity) kind-rows))
                         text-row (get by-kind :text)
                         gist-row (get by-kind :gist)
                         text-cos (if text-row (score/cosine qvec (:vector text-row)) 0.0)
                         gist-cos (if gist-row (score/cosine qvec (:vector gist-row)) 0.0)
                         lex (score/lexical query-text (get tokensets id)
                                            {:df df :n (count scenes)})
                         end-date (java.time.LocalDate/parse (subs (:ended-at scene) 0 10))
                         now-date (java.time.LocalDate/parse (subs now 0 10))
                         period (java.time.Period/between end-date now-date)
                         age (double (+ (* 360 (.getYears period))
                                        (* 30 (.getMonths period)) (.getDays period)))
                         rec (score/recency age hl)]
                   :when (or (seq kind-rows) (pos? lex))]
               {:scene-id id
                :episode-id (or (:episode-id scene) (:episode-id text-row) (:episode-id gist-row))
                :score (score/blend {:text text-cos :gist gist-cos :lex lex :rec rec} w)
                :text text-cos :gist gist-cos :lex lex :rec rec
                :terms (score/matched-terms query-text (get tokensets id))
                :gist-text (:gist scene)})
        ranked (vec (sort-by (juxt (comp - :score) :scene-id) hits))
        stale (frequencies (map :model (remove #(= model (:model %)) rows)))
        stale-warning (when (seq stale)
                        (str (str/join ", " (map (fn [[m n]] (str n " stale rows (" m ")")) stale))
                             " — run isaac episodes index --rebuild"))
        best-cos (when (seq ranked) (apply max (map #(max (:text %) (:gist %)) ranked)))
        floor-warning (when (and (seq ranked)
                                 (not (score/match? {:best-cos (or best-cos 0.0)
                                                      :lex (:lex (first ranked))}
                                                    (score/resolve-floor cfg (select-keys opts [:floor-cos])))))
                        (format "weak matches — nothing stands out (best cos %.2f)" (or best-cos 0.0)))
        warning (str/join "\n" (remove str/blank? [stale-warning floor-warning]))]
    (cond-> {:hits (if top (vec (take top ranked)) ranked)
             :model model :scene-count (count ranked)}
      (not (str/blank? warning)) (assoc :warning warning))))

(describe "isaac.session.episodes.recall.query"

  (describe "heap-delta"
    (it "reports used-heap growth across the index read"
      (should= 1024 (sut/heap-delta 4096 5120)))

    (it "floors at zero when a GC shrank the heap mid-read"
      (should= 0 (sut/heap-delta 5120 4096))))

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (with mem (fs/mem-fs))

  (before
    (fs/mkdirs @mem root))

  (it "errors when the index file is missing"
    (let [r (sut/query @mem root "cordelia" "wine" cfg {})]
      (should= :no-index (:error r))
      (should (re-find #"no index for crew cordelia" (:message r)))
      (should (re-find #"isaac episodes index" (:message r)))))

  (it "searches sealed scenes without opening any episode file"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "Wine" :text "pinot wine"
                     :ended-at "2026-03-01T10:05:00"}
                    {:id "s2" :gist "Race" :text "regatta"
                     :ended-at "2026-03-01T10:09:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [reads (atom [])
          original fs/slurp]
      (with-redefs [fs/slurp (fn [f path]
                              (swap! reads conj path)
                              (original f path))
                    store/list-scenes (fn [& _] (throw (ex-info "episode read" {})))
                    store/list-episodes (fn [& _] (throw (ex-info "episode list" {})))]
        (should= ["s1" "s2"] (mapv :scene-id (:hits (sut/query @mem root "cordelia" "wine" cfg {})))))
      (should= [] (filter #(re-find #"/episodes/|\\.md$" %) @reads))))

  (it "does not recall a deleted scene until the manual prune"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "Wine" :text "pinot wine"
                     :ended-at "2026-03-01T10:05:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (fs/delete @mem (str (store/episode-path root "cordelia" "ep1") "/s1.md"))
    (should= [] (:hits (sut/query @mem root "cordelia" "wine" cfg {}))))

  (it "returns the same complete ranking as scene-based recall for sealed and routine scenes"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "Wine pairing" :text "pinot wine"
                     :ended-at "2026-03-01T10:05:00"}
                    {:id "s2" :gist "Race" :text "regatta wine"
                     :ended-at "2026-02-01T10:09:00"}])
    (write-closed! @mem "cordelia" "ep2"
                   [{:id "s3" :gist "Routine wine" :text "wine" :routine true
                     :ended-at "2026-03-01T10:10:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (index/index-crew! @mem root "cordelia"
                       {:episodes {:embedding {:api "grover" :model "maxi-embed"}}} {})
    (let [opts {:now "2026-03-01T10:10:00" :top 2
                :weights {:text 0.7 :gist 0.4 :lex 2 :recency 0.2}}
          actual (sut/query @mem root "cordelia" "wine race" cfg opts)
          expected (scene-based-recall @mem root "cordelia" "wine race" cfg opts)]
      (should= expected (select-keys actual [:hits :model :scene-count :warning]))))

  (it "reuses parsed index data until an index file is rewritten"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "wine" :text "pinot" :ended-at "2026-03-01T10:05:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [reads (atom 0)
          original fs/slurp]
      (with-redefs [fs/slurp (fn [f path] (swap! reads inc) (original f path))]
        (sut/query @mem root "cordelia" "wine" cfg {})
        (let [first-reads @reads]
          (sut/query @mem root "cordelia" "wine" cfg {})
          (should= first-reads @reads)
          (fs/spit @mem (index/index-path root "cordelia")
                   (original @mem (index/index-path root "cordelia")))
          (sut/query @mem root "cordelia" "wine" cfg {})
          (should= (inc first-reads) @reads)))))

  (it "tells operators to rebuild an index without lexical data"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "wine" :text "pinot" :ended-at "2026-03-01T10:05:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [path (index/index-path root "cordelia")]
      (fs/spit @mem path (pr-str (dissoc (edn/read-string (fs/slurp @mem path)) :scenes)))
      (let [result (sut/query @mem root "cordelia" "wine" cfg {})]
        (should= :stale-index (:error result))
        (should (re-find #"run isaac episodes index \(keeps vectors" (:message result))))))

  (it "errors when zero rows match the configured model"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "wine" :text "pinot"
                     :started-at "2026-03-01T10:00:00"
                     :ended-at "2026-03-01T10:05:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [r (sut/query @mem root "cordelia" "wine"
                       {:episodes {:embedding {:api "grover" :model "maxi-embed"}}}
                       {})]
      (should= :no-rows (:error r))
      (should (re-find #"no rows for model maxi-embed" (:message r)))))

  (it "warns about stale rows when mixed models sit in the index"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "wine" :text "pinot"
                     :started-at "2026-03-01T10:00:00"
                     :ended-at "2026-03-01T10:05:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (index/index-crew! @mem root "cordelia"
                       {:episodes {:embedding {:api "grover" :model "maxi-embed"}}}
                       {})
    (let [r (sut/query @mem root "cordelia" "wine"
                       {:episodes {:embedding {:api "grover" :model "maxi-embed"}}}
                       {})]
      (should-be-nil (:error r))
      (should (re-find #"2 stale rows \(mini-embed\)" (:warning r)))
      (should (re-find #"--rebuild" (:warning r)))))

  (it "ranks the matching scene first and reports channel scores"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "2026-03-01-1000-s1x1"
                     :gist "wine" :text "wine"
                     :started-at "2026-03-01T10:00:00"
                     :ended-at "2026-03-01T10:05:00"}
                    {:id "2026-03-01-1006-s2x2"
                     :gist "race" :text "dawn"
                     :started-at "2026-03-01T10:06:00"
                     :ended-at "2026-03-01T10:09:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [r (sut/query @mem root "cordelia" "wine" cfg {})
          hits (:hits r)]
      (should-be-nil (:error r))
      (should= 2 (count hits))
      (should= "2026-03-01-1000-s1x1" (:scene-id (first hits)))
      (should (< (Math/abs (- 1.0 (:text (first hits)))) 1.0e-4))
      (should (< (Math/abs (- 1.0 (:gist (first hits)))) 1.0e-4))
      (should= 1.0 (:lex (first hits)))
      (should= "wine" (:gist-text (first hits)))))

  (it "breaks ties by scene-id ascending when recency is zeroed"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "2026-01-10-1000-oldx"
                     :gist "grog" :text "grog"
                     :started-at "2026-01-10T11:00:00"
                     :ended-at "2026-01-10T12:00:00"}
                    {:id "2026-03-10-1100-newx"
                     :gist "grog" :text "grog"
                     :started-at "2026-03-10T10:00:00"
                     :ended-at "2026-03-10T11:00:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [r (sut/query @mem root "cordelia" "grog" cfg
                       {:weights {:recency 0}
                        :now     "2026-03-10T12:00:00"})]
      (should= ["2026-01-10-1000-oldx" "2026-03-10-1100-newx"]
               (mapv :scene-id (:hits r)))))

  (it "reports recency 0.25 for a scene two half-lives old"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "2026-01-10-1000-oldx"
                     :gist "grog" :text "grog"
                     :started-at "2026-01-10T11:00:00"
                     :ended-at "2026-01-10T12:00:00"}
                    {:id "2026-03-10-1100-newx"
                     :gist "grog" :text "grog"
                     :started-at "2026-03-10T10:00:00"
                     :ended-at "2026-03-10T11:00:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [r    (sut/query @mem root "cordelia" "grog" cfg
                          {:now "2026-03-10T12:00:00"})
          old  (first (filter #(= "2026-01-10-1000-oldx" (:scene-id %)) (:hits r)))]
      (should= 0.25 (:rec old))))

  (it "attaches matched query terms on hits that contain them"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "wine" :text "wine"
                     :started-at "2026-03-01T10:00:00"
                     :ended-at "2026-03-01T10:05:00"}
                    {:id "s2" :gist "race" :text "dawn"
                     :started-at "2026-03-01T10:06:00"
                     :ended-at "2026-03-01T10:09:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [r    (sut/query @mem root "cordelia" "wine" cfg {})
          hit1 (first (:hits r))
          hit2 (second (:hits r))]
      (should= ["wine"] (:terms hit1))
      (should= [] (:terms hit2))))

  (it "serves lex on a rowless all-routine index and returns no hits for junk"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "Watch drill" :text "drill log entry alpha-9k2f" :routine true
                     :started-at "2026-03-01T10:00:00" :ended-at "2026-03-01T10:05:00"}
                    {:id "s2" :gist "Test suite run" :text "routine harness sweep" :routine true
                     :started-at "2026-03-01T10:06:00" :ended-at "2026-03-01T10:09:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [junk (sut/query @mem root "cordelia" "pheasant" cfg {})
          hit  (sut/query @mem root "cordelia" "alpha-9k2f" cfg {})]
      (should-be-nil (:error junk))
      (should= [] (:hits junk))
      (should-be-nil (:error hit))
      (should= ["s1"] (mapv :scene-id (:hits hit)))
      (should= 1.0 (:lex (first (:hits hit))))
      (should= 0.0 (:text (first (:hits hit))))
      (should= 0.0 (:gist (first (:hits hit))))))

  (it "still errors :no-rows on model mismatch, not emptiness"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "wine" :text "pinot"
                     :started-at "2026-03-01T10:00:00" :ended-at "2026-03-01T10:05:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [r (sut/query @mem root "cordelia" "wine"
                       {:episodes {:embedding {:api "grover" :model "maxi-embed"}}}
                       {})]
      (should= :no-rows (:error r))))

  (it "warns on a junk field and stays silent for a rare-term hit"
    (write-closed! @mem "cordelia" "ep1"
                   [{:id "s1" :gist "Reef charting" :text "soundings along the leeward passage"
                     :started-at "2026-03-01T10:00:00" :ended-at "2026-03-01T10:01:00"}
                    {:id "s2" :gist "Galley provisioning" :text "hardtack rations for the voyage"
                     :started-at "2026-03-01T10:02:00" :ended-at "2026-03-01T10:03:00"}
                    {:id "s3" :gist "Watch rotation" :text "night watch schedule dogged evenings"
                     :started-at "2026-03-01T10:04:00" :ended-at "2026-03-01T10:05:00"}
                    {:id "s4" :gist "Wine pairing" :text "a light pinot noir for the pheasant"
                     :started-at "2026-03-01T10:06:00" :ended-at "2026-03-01T10:07:00"}
                    {:id "s5" :gist "Signal flags" :text "two long flashes for the lighthouse"
                     :started-at "2026-03-01T10:08:00" :ended-at "2026-03-01T10:09:00"}])
    (index/index-crew! @mem root "cordelia" cfg {})
    (let [junk (sut/query @mem root "cordelia" "whoville" cfg
                          {:floor-cos 0.999})
          hit  (sut/query @mem root "cordelia" "lighthouse" cfg
                          {:weights {:lex 0}
                           :floor-cos 0.999})
          verbatim (sut/query @mem root "cordelia" "two long flashes for the lighthouse" cfg
                              {:floor-cos 0.999})]
      (should (re-find #"weak matches — nothing stands out \(best cos \d\.\d+\)" (:warning junk)))
      (should-be-nil (:error junk))
      (should= 5 (count (:hits junk)))
      (should-be-nil (:warning hit))
      (should (some #(= ["lighthouse"] (:terms %)) (:hits hit)))
      (should-be-nil (:warning verbatim))))
  )
