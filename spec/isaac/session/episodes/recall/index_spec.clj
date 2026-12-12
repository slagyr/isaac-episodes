(ns isaac.session.episodes.recall.index-spec
  (:require
    [isaac.session.episodes.store :as store]
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.session.episodes.recall.embedding :as embedding]
    [isaac.session.episodes.recall.index :as sut]
    [isaac.session.episodes.recall.query :as query]
    [isaac.session.episodes.recall.score :as score]
    [clojure.string :as str]
    [speclj.core :refer [before context describe it should should-not should= with]]))

(def ^:private root "/tmp-recall-root")

(defn- vector-cosine [query row]
  (score/cosine query (if (score/byte-array? (:vector row)) row
                          (if (map? row) (:vector row) row))))

(defn- cosine-parity! [query legacy converted]
  (should (< (Math/abs (- (vector-cosine query legacy)
                          (vector-cosine query converted))) 0.005)))

(defn- rank-parity! [queries legacy converted]
  (doseq [q queries]
    (let [rank (fn [rows] (mapv :scene-id (sort-by (juxt (comp - #(vector-cosine q %)) :scene-id) rows)))]
      (should= (rank legacy) (rank converted))
      (doseq [[old new] (map vector legacy converted)]
        (cosine-parity! q old new)))))

(defn- write-closed! [fs* crew episode-id scenes]
  (store/write-episode!
    fs* root
    {:id        episode-id
     :crew      crew
     :status    :closed
     :scene-ids (mapv :id scenes)
     :started-at (:started-at (first scenes))
     :ended-at   (:ended-at (last scenes))}
    scenes))

(describe "isaac.session.episodes.recall.index"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (with mem (fs/mem-fs))

  (before
    (fs/mkdirs @mem root))

  (it "index path is sessions/<crew>/recall/index.edn"
    (should= (str root "/sessions/cordelia/recall/index.edn")
             (sut/index-path root "cordelia")))

  (it "does not overwrite a damaged index on episode close"
    (let [crew "cordelia" cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          path (sut/index-path root crew) vectors (sut/vectors-path root crew)]
      (write-closed! @mem crew "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-crew! @mem root crew cfg {})
      (fs/write-bytes @mem vectors (.getBytes "damaged" "UTF-8"))
      (let [original (fs/slurp @mem path)]
        (log/capture-logs
          (should= :index-unreadable (:error (sut/index-episode! @mem root crew "ep1" cfg)))
          (should= original (fs/slurp @mem path))
          (should= "damaged" (String. (fs/read-bytes @mem vectors 0 (fs/size @mem vectors)) "UTF-8"))
          (should= 1 (count (filter #(and (= :recall/index-unreadable (:event %))
                                         (= :error (:level %)) (= crew (:crew %)) (:reason %))
                                   @log/captured-logs)))))))

  (it "does not replace a malformed or incomplete index on a plain crew run"
    (let [crew "cordelia" cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          path (sut/index-path root crew)]
      (write-closed! @mem crew "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (log/capture-logs
        (doseq [content ["not edn [" "{:format :unknown :rows [] :scale 10000}" "{:format :int8-scaled :rows []}"]]
        (fs/mkdirs @mem (sut/recall-dir root crew))
        (fs/spit @mem path content)
        (should= :index-unreadable (:error (sut/index-crew! @mem root crew cfg {})))
        (should= content (fs/slurp @mem path))))))

  (it "keeps a damaged published segment untouched on episode close"
    (let [crew "cordelia" cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          dir (sut/recall-dir root crew)]
      (write-closed! @mem crew "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-episode! @mem root crew "ep1" cfg)
      (let [manifest (fs/slurp @mem (str dir "/segments.edn"))
            name (first (edn/read-string manifest))
            meta-path (str dir "/" name ".edn")
            broken (assoc (edn/read-string (fs/slurp @mem meta-path)) :format :unknown)]
        (fs/spit @mem meta-path (pr-str broken))
        (log/capture-logs
          (should= :index-unreadable (:error (sut/index-episode! @mem root crew "ep1" cfg)))
          (should= manifest (fs/slurp @mem (str dir "/segments.edn")))
          (should= broken (edn/read-string (fs/slurp @mem meta-path)))))))

  (it "refuses an orphaned vector file when the metadata is missing"
    (let [crew "cordelia" cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          path (sut/vectors-path root crew)]
      (write-closed! @mem crew "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (fs/mkdirs @mem (sut/recall-dir root crew))
      (fs/write-bytes @mem path (byte-array [1 2 3]))
      (log/capture-logs
        (should= :index-unreadable (:error (sut/index-crew! @mem root crew cfg {})))
        (should= [1 2 3] (vec (fs/read-bytes @mem path 0 3))))))

  (it "counts each word once per scene when packing lexical metadata"
    (sut/write-index! @mem root "cordelia" []
                      {"s1" {:tokens ["wine" "wine" "red"]}
                       "s2" {:tokens ["wine" "grape"]}})
    (let [meta (edn/read-string (fs/slurp @mem (sut/index-path root "cordelia")))]
      (should= [1 1 2] (:df meta))
      (should= ["grape" "red" "wine"] (:vocabulary meta))))

  (it "packs 3000 scenes with 50 words each within ten seconds"
    (let [words (mapv #(str "word" %) (range 50))
          scenes (into {} (map (fn [i] [(str "s" i) {:tokens words}]) (range 3000)))
          started (System/nanoTime)]
      (sut/write-index! @mem root "cordelia" [] scenes)
      (should (< (/ (- (System/nanoTime) started) 1e9) 10.0))))

  (it "reads nothing when the index file is absent"
    (should= [] (sut/read-index @mem root "cordelia")))

  (it "round trips per-row scaled bytes including zero and differently scaled vectors"
    (let [rows [{:scene-id "s1" :vector (int-array [6000 0 8000])}
                {:scene-id "s2" :vector (int-array [-1000 0 0])}
                {:scene-id "s3" :vector (int-array [0 0 0])}]]
      (sut/write-index! @mem root "cordelia" rows)
      (let [meta (edn/read-string (fs/slurp @mem (sut/index-path root "cordelia")))
            loaded (sut/read-index @mem root "cordelia")]
        (should= :int8-scaled (:format meta))
        (should= [8000.0 1000.0 0.0] (mapv double (:scales meta)))
        (should= 9 (fs/size @mem (sut/vectors-path root "cordelia")))
        (should= [95 0 127 129 0 0 0 0 0]
                 (mapv #(bit-and 255 %) (fs/read-bytes @mem (sut/vectors-path root "cordelia") 0 9)))
        (should (every? #(instance? (Class/forName "[B") (:vector %)) loaded))
        (should (< (Math/abs (- 1.0 (score/cosine (score/normalize-vector [3 0 4]) (first loaded)))) 0.005)))))

  (it "converts short-le on first load without changing ranked recall or re-embedding"
    (let [path (sut/index-path root "cordelia")
          legacy [{:scene-id "s1" :model "mini" :vector (short-array [6000 0 8000])}
                  {:scene-id "s2" :model "mini" :vector (short-array [0 10000 0])}]
          bytes (doto (java.nio.ByteBuffer/allocate 12)
                  (.order java.nio.ByteOrder/LITTLE_ENDIAN))]
      (doseq [row legacy value (:vector row)] (.putShort bytes value))
      (fs/mkdirs @mem (sut/recall-dir root "cordelia"))
      (fs/spit @mem path (pr-str {:format :short-le :scale 10000 :row-count 2 :dims 3
                                 :rows (mapv #(dissoc % :vector) legacy)}))
      (fs/write-bytes @mem (sut/vectors-path root "cordelia") (.array bytes))
      (let [converted (sut/read-index @mem root "cordelia")]
        (rank-parity! [(score/normalize-vector [3 1 4]) (score/normalize-vector [0 1 1])]
                      legacy converted)
        (should (every? #(score/byte-array? (:vector %)) converted))
        (should= :int8-scaled (:format (edn/read-string (fs/slurp @mem path))))
        (should= 6 (fs/size @mem (sut/vectors-path root "cordelia"))))))

  (it "converts a legacy JSON index on the next index run without changing scores"
    (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          rows [{:episode-id "ep1" :scene-id "s1" :kind :gist :model "mini" :vector [6000 0 8000]}
                {:episode-id "ep1" :scene-id "s1" :kind :text :model "mini" :vector [0 10000 0]}]
          json-path (str (sut/recall-dir root "cordelia") "/vectors.json")]
      (write-closed! @mem "cordelia" "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (fs/mkdirs @mem (sut/recall-dir root "cordelia"))
      (fs/spit @mem (sut/index-path root "cordelia")
               (pr-str {:scale 10000 :dims 3 :rows (mapv #(dissoc % :vector) rows)}))
      (fs/spit @mem json-path (json/generate-string (mapv :vector rows)))
      (let [result (sut/index-crew! @mem root "cordelia" cfg {})]
        (should= 0 (:new result))
        (rank-parity! [(score/normalize-vector [4 0 3]) (score/normalize-vector [0 1 0])]
                      (mapv (fn [row] (update row :vector short-array)) rows)
                      (sut/read-index @mem root "cordelia"))
        (should= 2 (count (sut/read-index @mem root "cordelia")))
        (should-not (fs/exists? @mem json-path))
        (should= :int8-scaled (:format (edn/read-string (fs/slurp @mem (sut/index-path root "cordelia"))))))))

  (it "ranks the same scenes and scores before and after converting legacy vectors"
    (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}
          crew "cordelia"
          opts {:now "2026-03-02T10:00:00"}
          json-path (str (sut/recall-dir root crew) "/vectors.json")]
      (write-closed! @mem crew "ep1"
                     [{:id "s1" :gist "wine" :text "pinot"
                       :ended-at "2026-03-01T10:05:00"}
                      {:id "s2" :gist "race" :text "regatta"
                       :ended-at "2026-03-01T10:09:00"}])
      (sut/index-crew! @mem root crew cfg {})
      (let [search (sut/read-search-index @mem root crew)
            meta (edn/read-string (fs/slurp @mem (sut/index-path root crew)))
            rows (:rows meta)
            vectors (mapv (fn [{:keys [scene-id kind]}]
                            (vec (score/quantize-vector
                                   (score/normalize-vector
                                     (embedding/grover-vector (get-in {"s1" {:gist "wine" :text "pinot"}
                                                                        "s2" {:gist "race" :text "regatta"}}
                                                                       [scene-id kind])))))) rows)]
        (fs/spit @mem (sut/index-path root crew) (pr-str (dissoc meta :format :row-count :scales)))
        (fs/spit @mem json-path (json/generate-string vectors))
        (let [old-rows (mapv (fn [row v] (assoc row :vector (short-array v))) rows vectors)
              queries ["wine" "regatta" "pinot"]
              old-hits (let [cosine score/cosine]
                         (with-redefs [sut/read-search-index (fn [& _] (assoc search :rows old-rows))
                                       score/cosine (fn [q row] (cosine q (if (map? row) (:vector row) row)))]
                           (mapv #(query/query @mem root crew % cfg opts) queries)))]
          (sut/index-crew! @mem root crew cfg {})
          (rank-parity! (mapv #(score/normalize-vector (embedding/grover-vector %)) queries)
                        old-rows (sut/read-index @mem root crew))
          (doseq [[text previous] (map vector queries old-hits)]
            (let [current (query/query @mem root crew text cfg opts)
                  hits (:hits current)]
              (should= (:scene-count previous) (:scene-count current))
              (should= (:warning previous) (:warning current))
              (should= (mapv :scene-id (:hits previous)) (mapv :scene-id hits))
              (doseq [[old new] (map vector (:hits previous) hits)]
                (should (< (Math/abs (- (:score old) (:score new))) 0.005)))
              (should= #{"s1" "s2"} (set (map :scene-id hits)))
              (doseq [hit hits kind [:gist :text]]
                (let [q (score/normalize-vector (embedding/grover-vector text))
                      old (some #(when (and (= (:scene-id %) (:scene-id hit)) (= (:kind %) kind)) %)
                                old-rows)
                      new (some #(when (and (= (:scene-id %) (:scene-id hit)) (= (:kind %) kind)) %)
                                (sut/read-index @mem root crew))]
                  (cosine-parity! q old new)
                  (should (< (Math/abs (- (get hit kind) (vector-cosine q old))) 0.005))))))))))

  (it "row-key is scene-id + kind + model"
    (should= ["s1" :gist "mini-embed"]
             (sut/row-key {:scene-id "s1" :kind :gist :model "mini-embed"})))

  (it "keeps loaded vectors as compact byte arrays without widening"
    (sut/write-index! @mem root "cordelia"
                      [{:scene-id "s1" :kind :text :model "mini" :vector [3 0 4]}])
    (should (instance? (Class/forName "[B")
                       (:vector (first (sut/read-index @mem root "cordelia"))))))

  (it "stores vocabulary once and scene words as integer ids"
    (sut/write-index! @mem root "cordelia" []
                      {"s1" {:tokens #{"wine" "pinot"} :gist "Wine"}
                       "s2" {:tokens #{"wine"} :gist "Wine"}})
    (let [meta (edn/read-string (fs/slurp @mem (sut/index-path root "cordelia")))
          loaded (sut/read-search-index @mem root "cordelia")]
      (should (vector? (:vocabulary meta)))
      (should (instance? (Class/forName "[I") (get-in loaded [:scenes "s1" :tokens])))
      (should (instance? (Class/forName "[I") (:df loaded)))
      (should= 2 (aget ^ints (:df loaded) (get (:term-ids loaded) "wine")))))

  (it "adds to a pre-vocabulary packed index without losing old recall or reloading the warm cache"
    (let [crew "cordelia"
          cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          opts {:now "2026-03-02T10:00:00" :floor-cos 0}]
      (write-closed! @mem crew "ep1" [{:id "s1" :gist "wine" :text "pinot"
                                        :ended-at "2026-03-01T10:05:00"}])
      (sut/index-crew! @mem root crew cfg {})
      (let [path (sut/index-path root crew)
            meta (edn/read-string (fs/slurp @mem path))
            legacy (-> meta
                       (dissoc :vocabulary)
                       (assoc :scenes {"s1" {:episode-id "ep1" :ended-at "2026-03-01T10:05:00"
                                              :gist "wine" :tokens #{"wine" "pinot"}}}
                              :df {"wine" 1 "pinot" 1}))]
        (fs/spit @mem path (pr-str legacy)))
      (should= ["s1"] (mapv :scene-id (:hits (query/query @mem root crew "wine" cfg opts))))
      (write-closed! @mem crew "ep2" [{:id "s2" :gist "wine" :text "grape"
                                        :ended-at "2026-03-01T10:09:00"}])
      (should= 2 (:new (sut/index-episode! @mem root crew "ep2" cfg)))
      (with-redefs [fs/slurp (fn [& _] (throw (ex-info "cache reloaded" {})))]
        (let [index (sut/read-search-index @mem root crew)
              ids (:term-ids index)]
          (should= #{"s1" "s2"} (set (keys (:scenes index))))
          (should= 2 (aget ^ints (:df index) (ids "wine")))
          (should= 1 (aget ^ints (:df index) (ids "grape")))
          (should (instance? (Class/forName "[I") (get-in index [:scenes "s1" :tokens])))))
      (should= #{"s1" "s2"} (set (map :scene-id (:hits (query/query @mem root crew "wine" cfg opts)))))
      (should= ["grape"] (:terms (first (:hits (query/query @mem root crew "grape" cfg opts)))))))

  (it "converts old short segments on first load and keeps the appended byte rows warm"
    (let [crew "cordelia" cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
          dir (sut/recall-dir root crew)]
      (write-closed! @mem crew "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-crew! @mem root crew cfg {})
      (fs/mkdirs @mem dir)
      (let [name "segment-old"
            meta {:dims 3 :row-count 1 :rows [{:scene-id "s2" :kind :gist :model "mini"}]
                  :scenes {"s2" {:tokens [0] :gist "grape"}} :vocabulary ["grape"]}]
        (fs/spit @mem (str dir "/segments.edn") (pr-str [name]))
        (fs/spit @mem (str dir "/" name ".edn") (pr-str meta))
        (fs/write-bytes @mem (str dir "/" name ".bin") (byte-array [112 23 0 0 64 31]))
        (let [rows (:rows (sut/read-search-index @mem root crew))
              old-row {:scene-id "s2" :kind :gist :model "mini" :vector (short-array [6000 0 8000])}
              queries [(score/normalize-vector [3 1 4]) (score/normalize-vector [0 1 1])]]
          (rank-parity! queries (conj (vec (butlast rows)) old-row) rows)
          (should= 3 (count rows))
          (should (every? #(score/byte-array? (:vector %)) rows))
          (should= :int8-scaled (:format (edn/read-string (fs/slurp @mem (str dir "/" name ".edn")))))
          (should= 3 (fs/size @mem (str dir "/" name ".bin")))))))

  (it "adds a sealed episode without scanning old scenes or rewriting the base files"
    (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}]
      (write-closed! @mem "cordelia" "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-crew! @mem root "cordelia" cfg {})
      (sut/read-search-index @mem root "cordelia")
      (let [base (fs/slurp @mem (sut/index-path root "cordelia"))
            vectors (vec (fs/read-bytes @mem (sut/vectors-path root "cordelia") 0
                                         (fs/size @mem (sut/vectors-path root "cordelia"))))
            old (store/list-scenes @mem root "cordelia" "ep1")]
        (write-closed! @mem "cordelia" "ep2" [{:id "s2" :gist "red" :text "wine"}])
        (with-redefs [store/list-scenes (fn [fs* r c eid]
                                          (when (= "ep1" eid) (throw (ex-info "old scene read" {})))
                                          (if (= "ep2" eid) [{:id "s2" :gist "red" :text "wine"}]
                                              old))]
          (should= 2 (:new (sut/index-episode! @mem root "cordelia" "ep2" cfg))))
        (let [manifest (edn/read-string (fs/slurp @mem (str (sut/recall-dir root "cordelia") "/segments.edn")))
              segment (edn/read-string (fs/slurp @mem (str (sut/recall-dir root "cordelia") "/" (first manifest) ".edn")))]
          (should (vector? (:vocabulary segment)))
          (should (every? integer? (get-in segment [:scenes "s2" :tokens]))))
        (should= base (fs/slurp @mem (sut/index-path root "cordelia")))
        (should= vectors (vec (fs/read-bytes @mem (sut/vectors-path root "cordelia") 0
                                              (fs/size @mem (sut/vectors-path root "cordelia")))))
        (with-redefs [fs/slurp (fn [& _] (throw (ex-info "cache reloaded" {})))]
          (should= 4 (count (:rows (sut/read-search-index @mem root "cordelia"))))))))

  (it "a later sealed episode extends vocabulary and document frequency in the warm cache"
    (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}]
      (write-closed! @mem "cordelia" "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-crew! @mem root "cordelia" cfg {})
      (sut/read-search-index @mem root "cordelia")
      (write-closed! @mem "cordelia" "ep2" [{:id "s2" :gist "wine" :text "grape"}])
      (sut/index-episode! @mem root "cordelia" "ep2" cfg)
      (let [index (sut/read-search-index @mem root "cordelia")
            ids (:term-ids index)]
        (should= 2 (aget ^ints (:df index) (ids "wine")))
        (should= 1 (aget ^ints (:df index) (ids "grape")))
        (should (some #{(ids "grape")} (seq (get-in index [:scenes "s2" :tokens])))))))

  (it "starts an empty index from just the episode being sealed"
    (write-closed! @mem "cordelia" "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
    (with-redefs [store/list-episodes (fn [& _] (throw (ex-info "crew scanned" {})))]
      (should= 2 (:new (sut/index-episode! @mem root "cordelia" "ep1"
                                          {:episodes {:embedding {:api "grover" :model "mini"}}}))))
    (with-redefs [fs/slurp (fn [& _] (throw (ex-info "cache reloaded" {})))]
      (should= 2 (count (:rows (sut/read-search-index @mem root "cordelia"))))))

  (it "ignores an unfinished segment until its manifest is committed"
    (sut/write-index! @mem root "cordelia" [] {})
    (let [dir (sut/recall-dir root "cordelia")]
      (fs/spit @mem (str dir "/segment-orphan.edn") "{:rows [{:scene-id \"orphan\"}]}")
      (should= [] (sut/read-index @mem root "cordelia"))))

  (it "leaves the last committed index readable when a segment cannot be published"
    (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}]
      (write-closed! @mem "cordelia" "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-episode! @mem root "cordelia" "ep1" cfg)
      (write-closed! @mem "cordelia" "ep2" [{:id "s2" :gist "race" :text "regatta"}])
      (let [real-move fs/move]
        (with-redefs [fs/move (fn [& _] (throw (ex-info "power lost" {})))]
          (try (sut/index-episode! @mem root "cordelia" "ep2" cfg)
               (catch Exception _ nil)))
        (should= ["s1"] (distinct (mapv :scene-id (sut/read-index @mem root "cordelia"))))
        (should= 2 (:new (sut/index-episode! @mem root "cordelia" "ep2" cfg)))
        (should= ["s1" "s2"] (distinct (mapv :scene-id (sut/read-index @mem root "cordelia")))))))

  (it "a manual rebuild compacts published segments and prunes deleted scenes"
    (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}]
      (write-closed! @mem "cordelia" "ep1" [{:id "s1" :gist "wine" :text "pinot"}])
      (sut/index-episode! @mem root "cordelia" "ep1" cfg)
      (write-closed! @mem "cordelia" "ep2" [{:id "s2" :gist "race" :text "regatta"}])
      (sut/index-episode! @mem root "cordelia" "ep2" cfg)
      (should= 4 (count (sut/read-index @mem root "cordelia")))
      (fs/delete @mem (str (store/episode-path root "cordelia" "ep1") "/s1.md"))
      (sut/index-crew! @mem root "cordelia" cfg {:rebuild? true})
      (should= ["s2"] (distinct (mapv :scene-id (sut/read-index @mem root "cordelia"))))
      (should-not (fs/exists? @mem (str (sut/recall-dir root "cordelia") "/segments.edn")))))

  (it "keeps the 16-bit cosine ranking within the byte parity bar for 1000 unit vectors and 100 queries"
    (let [random (java.util.Random. 271828)
          vectors (mapv (fn [_] (score/normalize-vector
                                  (repeatedly 1536 #(.nextGaussian random)))) (range 1000))
          queries (mapv (fn [_] (score/normalize-vector
                                  (repeatedly 1536 #(.nextGaussian random)))) (range 100))
          shorts (mapv #(short-array (score/quantize-vector %)) vectors)]
      (sut/write-index! @mem root "cordelia"
                        (mapv (fn [i v] {:scene-id (str "s" i) :vector v}) (range) shorts))
      (let [bytes (sut/read-index @mem root "cordelia")
            same (atom 0) overlap (atom 0) error (atom 0.0)]
        (doseq [q queries]
          (let [baseline (mapv #(score/cosine q %) shorts)
                actual (mapv #(score/cosine q %) bytes)
                top (fn [scores] (take 10 (sort-by (fn [i] [(- (nth scores i)) i]) (range 1000))))
                a (vec (top baseline)) b (vec (top actual))]
            (when (= (first a) (first b)) (swap! same inc))
            (swap! overlap + (count (filter (set b) a)))
            (should (every? (set b) (take 5 a)))
            (swap! error max (reduce max (map #(Math/abs (- %1 %2)) baseline actual)))))
        (should (>= @same 98))
        (should (>= (/ @overlap 100.0) 9.8))
        (should (< @error 0.005)))))

  (context "index-crew!"
    (it "embeds gist and text for each sealed scene"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}]
        (write-closed! @mem "cordelia" "2026-03-01-1000-ab12"
                       [{:id "2026-03-01-1000-s1x1"
                         :started-at "2026-03-01T10:00:00"
                         :ended-at "2026-03-01T10:05:00"
                         :gist "wine" :text "pinot"
                         :start-id "a" :end-id "b" :seal-reason :migrate}])
        (let [result (sut/index-crew! @mem root "cordelia" cfg {})
              rows   (sut/read-index @mem root "cordelia")
              norm   (fn [text] (vec (score/quantize-vector (score/normalize-vector (embedding/grover-vector text)))))]
          (should= 2 (:new result))
          (should= ["2026-03-01-1000-ab12" "2026-03-01-1000-s1x1" :gist "mini-embed"]
                   ((juxt :episode-id :scene-id :kind :model) (first rows)))
          (should (< (Math/abs (- 1.0 (score/cosine (score/normalize-vector (embedding/grover-vector "wine")) (first rows)))) 0.005))
          (should (< (Math/abs (- 1.0 (score/cosine (score/normalize-vector (embedding/grover-vector "pinot")) (second rows)))) 0.005)))))

    (it "refreshes lexical metadata when another scene is sealed"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}]
        (write-closed! @mem "cordelia" "ep1"
                       [{:id "s1" :gist "Wine" :text "pinot wine" :ended-at "2026-03-01T10:05:00"}])
        (sut/index-crew! @mem root "cordelia" cfg {})
        (write-closed! @mem "cordelia" "ep2"
                       [{:id "s2" :gist "Wine" :text "red wine" :ended-at "2026-03-01T10:09:00"}])
        (sut/index-crew! @mem root "cordelia" cfg {})
        (let [{:keys [scenes df]} (sut/read-search-index @mem root "cordelia")]
          (should= 2 (count scenes))
          (should= 2 (aget ^ints df (get (:term-ids (sut/read-search-index @mem root "cordelia")) "wine")))
          (should= "ep2" (get-in scenes ["s2" :episode-id]))
          (should= #{"wine" "red"}
                   (set (map (:vocabulary (sut/read-search-index @mem root "cordelia"))
                             (get-in scenes ["s2" :tokens])))))))

    (it "is idempotent by (scene-id, kind, model)"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}]
        (write-closed! @mem "cordelia" "ep1"
                       [{:id "s1" :gist "wine" :text "pinot"
                         :started-at "2026-03-01T10:00:00"
                         :ended-at "2026-03-01T10:05:00"}])
        (should= 2 (:new (sut/index-crew! @mem root "cordelia" cfg {})))
        (should= 0 (:new (sut/index-crew! @mem root "cordelia" cfg {})))))

    (it "rebuild drops existing rows and re-embeds"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}]
        (write-closed! @mem "cordelia" "ep1"
                       [{:id "s1" :gist "wine" :text "pinot"
                         :started-at "2026-03-01T10:00:00"
                         :ended-at "2026-03-01T10:05:00"}])
        (sut/index-crew! @mem root "cordelia" cfg {})
        (write-closed! @mem "cordelia" "ep1"
                       [{:id "s1" :gist "grog" :text "rum"
                         :started-at "2026-03-01T10:00:00"
                         :ended-at "2026-03-01T10:05:00"}])
        (let [result (sut/index-crew! @mem root "cordelia" cfg {:rebuild? true})
              norm   (fn [text] (vec (score/quantize-vector (score/normalize-vector (embedding/grover-vector text)))))]
          (should= 2 (:new result))
          (should= 2 (count (sut/read-index @mem root "cordelia"))))))

    (it "returns :no-embedding without writing an index"
      (write-closed! @mem "cordelia" "ep1"
                     [{:id "s1" :gist "wine" :text "pinot"}])
      (let [result (sut/index-crew! @mem root "cordelia" {} {})]
        (should= :no-embedding (:error result))
        (should-not (fs/exists? @mem (sut/index-path root "cordelia")))))

    (it "keeps old-model rows when the embedding model switches"
      (write-closed! @mem "cordelia" "ep1"
                     [{:id "s1" :gist "wine" :text "pinot"
                       :started-at "2026-03-01T10:00:00"
                       :ended-at "2026-03-01T10:05:00"}])
      (sut/index-crew! @mem root "cordelia"
                       {:episodes {:embedding {:api "grover" :model "mini-embed"}}}
                       {})
      (let [result (sut/index-crew! @mem root "cordelia"
                                    {:episodes {:embedding {:api "grover" :model "maxi-embed"}}}
                                    {})]
        (should= 2 (:new result))
        (should= 4 (count (sut/read-index @mem root "cordelia")))))

    (it "skips routine scenes and reports the skip count"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}]
        (write-closed! @mem "cordelia" "ep1"
                       [{:id "s1" :gist "wine" :text "pinot"
                         :started-at "2026-03-01T10:00:00"
                         :ended-at "2026-03-01T10:05:00"}
                        {:id "s2" :gist "drill" :text "rig" :routine true
                         :started-at "2026-03-01T10:06:00"
                         :ended-at "2026-03-01T10:09:00"}])
        (let [result (sut/index-crew! @mem root "cordelia" cfg {})
              rows   (sut/read-index @mem root "cordelia")]
          (should= 2 (:new result))
          (should= 1 (:skipped-routine result))
          (should= ["s1"] (distinct (mapv :scene-id rows))))))

    (it "prunes rows for deleted sessions and missing scene files without re-embedding"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
            sid "live-session"
            gone "gone-session"]
        (doseq [[session-id episode-id scene-id] [[sid "ep1" "s1"] [sid "ep2" "s2"] [gone "ep3" "s3"]]]
          (fs/mkdirs @mem (str root "/sessions/cordelia/" session-id))
          (fs/spit @mem (str root "/sessions/cordelia/" session-id "/session.edn")
                   (pr-str {:id session-id :crew "cordelia"}))
          (store/write-episode! @mem root
                                {:id episode-id :crew "cordelia" :session-id session-id :status :closed}
                                [{:id scene-id :gist "wine" :text "pinot"}]))
        (should= 6 (:new (sut/index-crew! @mem root "cordelia" cfg {})))
        (fs/delete @mem (str root "/sessions/cordelia/" gone "/session.edn"))
        (fs/delete @mem (store/nested-scene-md-path root "cordelia" sid "ep2" "s2"))
        (let [result (sut/index-crew! @mem root "cordelia" cfg {})]
          (should= 4 (:dropped result))
          (should= 0 (:new result))
          (should= ["s1"] (distinct (mapv :scene-id (sut/read-index @mem root "cordelia")))))))

    (it "prunes migrated episode rows when their backing session is deleted"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
            sid "deleted-session"
            crew "cordelia"
            session-path (str root "/sessions/" crew "/" sid "/session.edn")]
        (fs/mkdirs @mem (str root "/sessions/" crew "/" sid))
        (fs/spit @mem session-path (pr-str {:id sid :crew crew}))
        (store/write-episode! @mem root
                              {:id "migrated-ep" :crew crew :migrated-from sid :status :closed
                               :scene-ids ["s1"]}
                              [{:id "s1" :gist "wine" :text "pinot"}])
        (should= 2 (:new (sut/index-crew! @mem root crew cfg {})))
        (fs/delete @mem session-path)
        (let [result (sut/index-crew! @mem root crew cfg {})]
          (should= 2 (:dropped result))
          (should= 0 (:new result))
          (should= [] (sut/read-index @mem root crew)))))

    (it "does not create rows for a deleted scene still declared by its episode"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini"}}}
            sid "live-session"
            calls (atom [])
            real-embed embedding/embed-texts]
        (fs/mkdirs @mem (str root "/sessions/cordelia/" sid))
        (fs/spit @mem (str root "/sessions/cordelia/" sid "/session.edn")
                 (pr-str {:id sid :crew "cordelia"}))
        (store/write-episode! @mem root
                              {:id "ep1" :crew "cordelia" :session-id sid :status :closed
                               :scene-ids ["s1"]}
                              [{:id "s1" :gist "wine" :text "pinot"}])
        (sut/index-crew! @mem root "cordelia" cfg {})
        (fs/delete @mem (store/nested-scene-md-path root "cordelia" sid "ep1" "s1"))
        (with-redefs [embedding/embed-texts (fn [cfg texts]
                                            (swap! calls conj texts)
                                            (real-embed cfg texts))]
          (let [result (sut/index-crew! @mem root "cordelia" cfg {})]
            (should= 2 (:dropped result))
            (should= 0 (:new result))
            (should= [] (sut/read-index @mem root "cordelia"))
            (should= [["ok"]] @calls)))))

    (it "probes the embedder with a non-empty string so OpenAI-compatible APIs accept it"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}
            first-texts (atom nil)
            real-embed embedding/embed-texts]
        (write-closed! @mem "cordelia" "ep1"
                       [{:id "s1" :gist "wine" :text "pinot"
                         :started-at "2026-03-01T10:00:00"
                         :ended-at "2026-03-01T10:05:00"}])
        (with-redefs [embedding/embed-texts
                      (fn [cfg texts]
                        (when (nil? @first-texts)
                          (reset! first-texts texts))
                        (real-embed cfg texts))]
          (sut/index-crew! @mem root "cordelia" cfg {}))
        (should= 1 (count @first-texts))
        (should-not (str/blank? (first @first-texts)))))
    )

  (context "embed batching"
    (it "embeds in bounded batches so corpus-scale runs cannot time out one request"
      (let [cfg {:episodes {:embedding {:api "grover" :model "mini-embed"}}}
            batch-sizes (atom [])
            real-embed embedding/embed-texts
            scenes (mapv (fn [i]
                           {:id (format "2026-03-01-1000-s%03d" i)
                            :started-at "2026-03-01T10:00:00"
                            :ended-at   "2026-03-01T10:05:00"
                            :gist (str "gist" i)
                            :text (str "text" i)})
                         (range 40))]
        (write-closed! @mem "cordelia" "2026-03-01-1000-ab12" scenes)
        (with-redefs [embedding/embed-texts
                      (fn [cfg texts]
                        (swap! batch-sizes conj (count texts))
                        (real-embed cfg texts))]
          (should= 80 (:new (sut/index-crew! @mem root "cordelia" cfg {}))))
        ;; capability probe (1 text) + ceil(80/64) batches
        (should= [1 64 16] @batch-sizes)))
    )
  )
