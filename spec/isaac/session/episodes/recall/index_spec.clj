(ns isaac.session.episodes.recall.index-spec
  (:require
    [isaac.session.episodes.store :as store]
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [isaac.foundation.fs :as fs]
    [isaac.session.episodes.recall.embedding :as embedding]
    [isaac.session.episodes.recall.index :as sut]
    [isaac.session.episodes.recall.query :as query]
    [isaac.session.episodes.recall.score :as score]
    [clojure.string :as str]
    [speclj.core :refer [before context describe it should should-not should= with]]))

(def ^:private root "/tmp-recall-root")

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

  (it "reads nothing when the index file is absent"
    (should= [] (sut/read-index @mem root "cordelia")))

  (it "writes and reads packed metadata + quantized unit vectors"
    (let [rows [{:episode-id "ep1" :scene-id "s1" :kind :gist :model "mini-embed" :vector [3.0 0.0 4.0]}]]
      (sut/write-index! @mem root "cordelia" rows)
      (let [got (sut/read-index @mem root "cordelia")]
        (should= 1 (count got))
        (should= "ep1" (:episode-id (first got)))
        (should= :gist (:kind (first got)))
        (should (score/int-array? (:vector (first got))))
        (should= [6000 0 8000] (vec (:vector (first got)))))))

  (it "writes little-endian shorts in row order with dimensions and count"
    (let [rows [{:session-id "session1" :episode-id "ep1" :scene-id "s1" :kind :gist :model "mini"
                 :vector (int-array [-10000 0 10000])}
                {:session-id "session1" :episode-id "ep1" :scene-id "s1" :kind :text :model "mini"
                 :vector (int-array [17 -42 301])}]]
      (sut/write-index! @mem root "cordelia" rows)
      (let [meta (edn/read-string (fs/slurp @mem (sut/index-path root "cordelia")))]
        (should= :short-le (:format meta))
        (should= 3 (:dims meta))
        (should= 2 (:row-count meta)))
      (should= 12 (fs/size @mem (sut/vectors-path root "cordelia")))
      (should= [240 216 0 0 16 39 17 0 214 255 45 1]
               (mapv #(bit-and 255 %) (fs/read-bytes @mem (sut/vectors-path root "cordelia") 0 12)))
      (should= (mapv #(dissoc % :vector) rows)
               (mapv #(dissoc % :vector) (sut/read-index @mem root "cordelia")))
      (should= (mapv (comp vec :vector) rows)
               (mapv (comp vec :vector) (sut/read-index @mem root "cordelia")))
      (should-not (fs/exists? @mem (str (sut/recall-dir root "cordelia") "/vectors.json")))))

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
      (let [old (mapv (comp vec :vector) (sut/read-index @mem root "cordelia"))
            result (sut/index-crew! @mem root "cordelia" cfg {})]
        (should= 0 (:new result))
        (should= old (mapv (comp vec :vector) (sut/read-index @mem root "cordelia")))
        (should-not (fs/exists? @mem json-path))
        (should= :short-le (:format (edn/read-string (fs/slurp @mem (sut/index-path root "cordelia"))))))))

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
      (let [meta (edn/read-string (fs/slurp @mem (sut/index-path root crew)))
            vectors (mapv (comp vec :vector) (sut/read-index @mem root crew))]
        (fs/spit @mem (sut/index-path root crew)
                 (pr-str (dissoc meta :format :row-count)))
        (fs/spit @mem json-path (json/generate-string vectors))
        (let [old (select-keys (query/query @mem root crew "wine" cfg opts)
                               [:hits :scene-count :warning])]
          (sut/index-crew! @mem root crew cfg {})
          (should= old (select-keys (query/query @mem root crew "wine" cfg opts)
                                    [:hits :scene-count :warning]))))))

  (it "row-key is scene-id + kind + model"
    (should= ["s1" :gist "mini-embed"]
             (sut/row-key {:scene-id "s1" :kind :gist :model "mini-embed"})))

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
          (should= (norm "wine") (vec (:vector (first rows))))
          (should= (norm "pinot") (vec (:vector (second rows)))))))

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
          (should= 2 (get df "wine"))
          (should= "ep2" (get-in scenes ["s2" :episode-id]))
          (should= #{"wine" "red"} (get-in scenes ["s2" :tokens])))))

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
          (should= [(norm "grog") (norm "rum")]
                   (mapv (comp vec :vector) (sut/read-index @mem root "cordelia"))))))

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
