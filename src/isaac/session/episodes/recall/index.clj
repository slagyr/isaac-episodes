(ns isaac.session.episodes.recall.index
  "Per-crew retrieval index with little-endian 16-bit vectors and legacy JSON reads."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [isaac.session.episodes.store :as store]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.session.episodes.recall.embedding :as embedding]
    [isaac.session.episodes.recall.score :as score]
    [isaac.agent.session.store.impl-common :as impl])
  (:import (java.nio ByteBuffer ByteOrder)))

(defn recall-dir [root crew]
  (str (impl/crew-sessions-dir root crew) "/recall"))

(defn index-path [root crew]
  (str (recall-dir root crew) "/index.edn"))

(defn vectors-path [root crew]
  (str (recall-dir root crew) "/vectors.bin"))

(defn- json-path [root crew]
  (str (recall-dir root crew) "/vectors.json"))

(defn- encode-vectors [rows dims]
  (let [buffer (doto (ByteBuffer/allocate (* 2 dims (count rows)))
                 (.order ByteOrder/LITTLE_ENDIAN))
        shorts (.asShortBuffer buffer)]
    (doseq [row rows]
      (.put shorts (short-array (map short (:vector row)))))
    (.array buffer)))

(defn- decode-vectors [bytes dims row-count]
  (when (and bytes (or (pos? dims) (zero? row-count))
             (= (alength ^bytes bytes) (* 2 dims row-count)))
    (let [shorts (.asShortBuffer (doto (ByteBuffer/wrap bytes)
                                   (.order ByteOrder/LITTLE_ENDIAN)))
          data (short-array (* dims row-count))]
      (.get shorts data)
      (mapv (fn [i]
              (int-array (map int (java.util.Arrays/copyOfRange data (* i dims) (* (inc i) dims)))))
            (range row-count)))))

(defn- read-vectors [fs* root crew meta]
  (let [rows (count (:rows meta))]
    (if (= :short-le (:format meta))
      (when (and (= rows (:row-count meta))
                 (fs/exists? fs* (vectors-path root crew)))
        (decode-vectors (fs/read-bytes fs* (vectors-path root crew) 0
                                       (fs/size fs* (vectors-path root crew)))
                        (:dims meta) rows))
      (when (and (:scale meta) (fs/exists? fs* (json-path root crew)))
        (try
          (let [vectors (mapv int-array (json/parse-string (fs/slurp fs* (json-path root crew))))]
            (when (and (= rows (count vectors))
                       (every? #(= (:dims meta) (count %)) vectors)) vectors))
          (catch Exception _ nil))))))

(defn- ->packed
  "Coerce a row vector to quantized ints (idempotent for int arrays)."
  [v]
  (cond
    (score/int-array? v)   v
    (score/float-array? v) (score/quantize-vector v)
    :else                  (score/quantize-vector (score/normalize-vector v))))

(defonce ^:private search-cache (atom {}))

(defn write-index!
  "Overwrite packed index.edn + vectors.bin. Vectors unit-normalized and
   quantized at write."
  ([fs* root crew rows] (write-index! fs* root crew rows nil))
  ([fs* root crew rows scenes]
  (let [packed    (mapv (fn [row]
                          (assoc row :vector (->packed (:vector row))))
                        rows)
        dims      (if (seq packed)
                    (count (:vector (first packed)))
                    0)
        model     (or (:model (last packed)) "")
        meta      {:format :short-le
                   :row-count (count packed)
                   :dims  dims
                   :model model
                   :scale (long score/VECTOR_SCALE)
                   :scenes scenes
                   :df    (when scenes (frequencies (mapcat :tokens (vals scenes))))
                   :rows  (mapv #(select-keys % [:session-id :episode-id :scene-id :kind :model])
                                packed)}
        meta-path (index-path root crew)
        vec-path  (vectors-path root crew)]
    (fs/mkdirs fs* (or (fs/parent meta-path) "/"))
    (fs/write-bytes fs* vec-path (encode-vectors packed dims))
    (fs/spit fs* meta-path (impl/write-edn meta))
    (when (fs/exists? fs* (json-path root crew))
      (fs/delete fs* (json-path root crew)))
    (swap! search-cache dissoc [fs* root crew])
    packed)))

(defn- index-stamp [fs* path]
  [(fs/modified fs* path) (fs/size fs* path)])

(defn- load-index [fs* root crew]
  (when (fs/exists? fs* (index-path root crew))
    (let [meta (edn/read-string (fs/slurp fs* (index-path root crew)))
          vecs (read-vectors fs* root crew meta)]
      (when (and (:scale meta) vecs)
        {:rows (mapv (fn [row v] (assoc row :vector v)) (:rows meta) vecs)
         :scenes (:scenes meta) :df (:df meta)}))))

(defn read-search-index
  "Read lexical and vector index once per crew, until either file changes."
  [fs* root crew]
  (let [meta-path (index-path root crew)
        key [fs* root crew]
        stamp [(index-stamp fs* meta-path)
               (index-stamp fs* (vectors-path root crew))
               (index-stamp fs* (json-path root crew))]]
    (if (= stamp (get-in @search-cache [key :stamp]))
      (get-in @search-cache [key :value])
      (let [value (load-index fs* root crew)]
        (swap! search-cache assoc key {:stamp stamp :value value})
        value))))

(defn read-index
  "Packed rows with primitive int vectors, or [] when absent or unreadable."
  [fs* root crew]
  (or (:rows (load-index fs* root crew)) []))

(defn row-key [row]
  [(:scene-id row) (:kind row) (:model row)])

(defn- configured-model [cfg]
  (get-in cfg [:episodes :embedding :model]))

(defn- scene-payloads [scene]
  [{:kind :gist :text (or (:gist scene) "")}
   {:kind :text :text (or (:text scene) "")}])

(defn- list-closed-scenes
  "All sealed scenes across closed/partial episodes for a crew.
   Returns [{:episode-id :scene ...}]."
  [fs* root crew]
  (mapcat (fn [ep]
            (let [eid (:id ep)
                  sid (:session-id ep)
                  backing (or sid (:migrated-from ep) (when (:thread ep) eid))
                  legacy-backing (when (and (:thread ep) (not= sid eid)) eid)]
              (map (fn [scene]
                     {:session-id (or sid (:thread ep)) :backing-session backing
                      :legacy-backing legacy-backing
                      :episode-id eid :scene scene})
                   (store/list-scenes fs* root crew eid))))
          (store/list-episodes fs* root crew)))

(def ^:private EMBED_BATCH 64)

(defn- embed-batched
  "Embed texts in EMBED_BATCH chunks — one corpus-sized request would blow
   the embedder's HTTP timeout. Prints progress when more than one batch.
   Returns a vector of vectors, or the error map from the failing batch."
  [cfg texts]
  (let [total (count texts)
        verbose? (> total EMBED_BATCH)]
    (loop [remaining texts
           acc []]
      (if (empty? remaining)
        acc
        (let [batch  (vec (take EMBED_BATCH remaining))
              result (embedding/embed-texts cfg batch)]
          (if (:error result)
            result
            (let [acc (into acc (:vectors result))]
              (when verbose?
                (println (str "  embedded " (count acc) "/" total)))
              (recur (drop EMBED_BATCH remaining) acc))))))))

(defn index-crew!
  "Embed sealed scenes into the per-crew packed index.

   Returns {:new N} on success, or {:error :no-embedding :message ...}.
   `--rebuild` (`:rebuild? true`) drops existing rows first."
  [fs* root crew cfg {:keys [rebuild?]}]
  ;; OpenAI-compatible /embeddings rejects empty input; ollama did not.
  (let [embedder-result (embedding/embed-texts cfg ["ok"])]
    (if (:error embedder-result)
      embedder-result
      (let [model    (or (configured-model cfg) "")
            existing (if rebuild? [] (read-index fs* root crew))
            pairs    (->> (list-closed-scenes fs* root crew)
                          (filter :scene)
                          (filter (fn [{:keys [backing-session legacy-backing]}]
                                    (or (nil? backing-session)
                                        (fs/exists? fs* (impl/session-edn-for root backing-session crew fs*))
                                        (and legacy-backing
                                             (fs/exists? fs* (impl/session-edn-for root legacy-backing crew fs*)))))))
            valid?   (set (map (fn [{:keys [episode-id scene]}] [episode-id (:id scene)]) pairs))
            kept-existing (filterv #(contains? valid? [(:episode-id %) (:scene-id %)]) existing)
            dropped  (- (count existing) (count kept-existing))
            keyed    (into {} (map (juxt row-key identity) kept-existing))
            skipped-routine (count (filter #(true? (get-in % [:scene :routine])) pairs))
            indexable (remove #(true? (get-in % [:scene :routine])) pairs)
            needed   (for [{:keys [session-id episode-id scene]} indexable
                           {:keys [kind text]} (scene-payloads scene)
                           :let [k [(:id scene) kind model]]
                           :when (not (contains? keyed k))]
                       {:session-id session-id
                        :episode-id episode-id
                        :scene-id   (:id scene)
                        :kind       kind
                        :model      model
                        :text       text})
            texts    (mapv :text needed)
            vectors  (when (seq texts) (embed-batched cfg texts))]
        (if (and (map? vectors) (:error vectors))
          vectors
          (let [fresh (mapv (fn [row v]
                              (-> row
                                  (dissoc :text)
                                  (assoc :vector (score/normalize-vector v))))
                            needed
                            (or vectors []))
                kept  kept-existing
                rows  (vec (concat kept fresh))]
            (when (fs/exists? fs* (json-path root crew))
              (log/warn :recall/legacy-vectors-converted :crew crew))
            (when (or rebuild? (seq fresh) (seq existing) (pos? skipped-routine))
              (write-index! fs* root crew rows
                            (into {} (map (fn [{:keys [episode-id scene]}]
                                            [(:id scene)
                                             {:episode-id episode-id
                                              :ended-at (:ended-at scene)
                                              :gist (:gist scene)
                                              :tokens (score/token-set (str (:gist scene) " " (:text scene)))}])
                                          pairs))))
            (when (pos? dropped) (log/info :recall/rows-dropped :crew crew :count dropped))
            {:new (count fresh)
             :dropped dropped
             :skipped-routine skipped-routine
             :rows rows}))))))
