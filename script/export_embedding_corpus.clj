;; Run with clojure -M script/export_embedding_corpus.clj <output.json> [crew ...]
;; Output contains private scene text and vectors: NEVER commit it.
;; Use --max-rows N to sample for a quick validation; omit for full evaluation.
(require '[clojure.java.io :as io]
         '[cheshire.core :as json]
         '[isaac.foundation.fs :as fs]
         '[isaac.session.episodes.store :as store]
         '[isaac.session.episodes.recall.index :as index]
         '[isaac.session.episodes.recall.score :as score])
(let [[output & args] *command-line-args*
      [crews max-rows] (if-let [n (some #{"--max-rows"} args)]
                         [(take-while #(not= % n) args) (Long/parseLong (second (drop-while #(not= % n) args)))]
                         [args Long/MAX_VALUE])
      root (str (System/getProperty "user.home") "/.isaac")
      fs* (fs/real-fs)]
  (when-not (and output (seq crews))
    (throw (ex-info "Usage: clojure -M script/export_embedding_corpus.clj <output.json> <crew>..." {})))
  (with-open [out (io/writer output)]
    (.write out "[")
    (let [first? (atom true)
          counter (atom 0)]
      (doseq [crew crews
              :while (< @counter max-rows)
              :let [crew (keyword crew)
                    rows (:rows (index/read-search-index fs* root crew))
                    episodes (group-by :episode-id rows)]
              [episode-id episode-rows] episodes
              :while (< @counter max-rows)
              :let [scenes (into {} (map (juxt :id identity) (store/list-scenes fs* root crew episode-id)))]
              row episode-rows
              :while (< @counter max-rows)
              :when (= "text-embedding-3-small" (:model row))
              :let [scene (get scenes (:scene-id row))]
              :when (and scene (not (:routine scene)) (< @counter max-rows))]
        (when-not @first? (.write out ","))
        (reset! first? false)
        (swap! counter inc)
        (.write out (json/generate-string {:id (str (name crew) "/" (:episode-id row) "/" (:scene-id row) "/" (name (:kind row)))
                                           :text (if (= :gist (:kind row)) (:gist scene) (:text scene))
                                           :baseline (vec (score/normalize-vector
                                                            (mapv #(* (double %) (double (:scale row))) (:vector row))))}))))
    (.write out "]")))
