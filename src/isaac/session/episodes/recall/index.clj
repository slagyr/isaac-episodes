(ns isaac.session.episodes.recall.index
  "Per-crew retrieval index: <root>/sessions/<crew>/recall/index.edn + vectors.json.

   Metadata {:dims :model :scale :rows [...] :scenes {...} :df {...}}.
   Row order = vectors.json order. Vectors are unit-normalized then
   quantized to ints at score/VECTOR_SCALE — JSON ints load through
   compiled cheshire + int-array coercion (~100ms at corpus scale; every
   byte-level or per-element alternative measured seconds in bb).
   Legacy index.ednl / vectors.bin are ignored. Derived — always rebuildable."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [isaac.session.episodes.store :as store]
    [isaac.foundation.fs :as fs]
    [isaac.session.episodes.recall.embedding :as embedding]
    [isaac.session.episodes.recall.score :as score]
    [isaac.agent.session.store.impl-common :as impl]))

(defn recall-dir [root crew]
  (str (impl/crew-sessions-dir root crew) "/recall"))

(defn index-path [root crew]
  (str (recall-dir root crew) "/index.edn"))

(defn vectors-path [root crew]
  (str (recall-dir root crew) "/vectors.json"))

(defn vectors-raw
  "Raw vectors.json contents, or nil when absent."
  [fs* root crew]
  (let [path (vectors-path root crew)]
    (when (fs/exists? fs* path)
      (fs/slurp fs* path))))

(defn- ->packed
  "Coerce a row vector to quantized ints (idempotent for int arrays)."
  [v]
  (cond
    (score/int-array? v)   v
    (score/float-array? v) (score/quantize-vector v)
    :else                  (score/quantize-vector (score/normalize-vector v))))

(defonce ^:private search-cache (atom {}))

(defn write-index!
  "Overwrite packed index.edn + vectors.json. Vectors unit-normalized and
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
        meta      {:dims  dims
                   :model model
                   :scale (long score/VECTOR_SCALE)
                   :scenes scenes
                   :df    (when scenes (frequencies (mapcat :tokens (vals scenes))))
                   :rows  (mapv #(select-keys % [:session-id :episode-id :scene-id :kind :model])
                                packed)}
        meta-path (index-path root crew)
        vec-path  (vectors-path root crew)]
    (fs/mkdirs fs* (or (fs/parent meta-path) "/"))
    (fs/spit fs* meta-path (impl/write-edn meta))
    (fs/spit fs* vec-path (json/generate-string (mapv (comp vec seq :vector) packed)))
    (swap! search-cache dissoc [fs* root crew])
    packed)))

(defn- index-stamp [fs* path]
  [(fs/modified fs* path) (fs/size fs* path)])

(defn read-search-index
  "Read the lexical and vector index once per crew, until either file changes."
  [fs* root crew]
  (let [meta-path (index-path root crew)
        vec-path (vectors-path root crew)
        key [fs* root crew]
        stamp [(index-stamp fs* meta-path) (index-stamp fs* vec-path)]]
    (if (= stamp (get-in @search-cache [key :stamp]))
      (get-in @search-cache [key :value])
      (let [meta (when (fs/exists? fs* meta-path)
                   (edn/read-string (fs/slurp fs* meta-path)))
            raw (vectors-raw fs* root crew)
            vecs (when raw
                   (try (mapv int-array (json/parse-string raw))
                        (catch Exception _ nil)))
            rows (vec (:rows meta))
            value (when (and (:scale meta) vecs (= (count rows) (count vecs)))
                    {:rows (mapv (fn [row v] (assoc row :vector v)) rows vecs)
                     :scenes (:scenes meta) :df (:df meta)})]
        (swap! search-cache assoc key {:stamp stamp :value value})
        value))))

(defn read-index
  "Packed rows with :vector as a primitive int array, or [] when absent
   or unreadable (row/vector count mismatch, missing :scale — treated as
   no index so `episodes index` re-embeds). Legacy formats are ignored."
  [fs* root crew]
  (let [path (index-path root crew)]
    (if-not (fs/exists? fs* path)
      []
      (let [meta (edn/read-string (or (fs/slurp fs* path) "{}"))
            rows (vec (or (:rows meta) []))
            raw  (vectors-raw fs* root crew)
            vecs (when raw
                   (try (mapv int-array (json/parse-string raw))
                        (catch Exception _ nil)))]
        (if (or (nil? (:scale meta))
                (nil? vecs)
                (not= (count rows) (count vecs)))
          []
          (mapv (fn [row v] (assoc row :vector v)) rows vecs))))))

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
                  sid (or (:session-id ep) (:thread ep))]
              (map (fn [scene]
                     {:session-id sid :episode-id eid :scene scene})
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
            keyed    (into {} (map (juxt row-key identity) existing))
            pairs    (list-closed-scenes fs* root crew)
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
                kept  (if rebuild? [] existing)
                rows  (vec (concat kept fresh))]
            (when (or rebuild? (seq fresh) (seq existing) (pos? skipped-routine))
              (write-index! fs* root crew rows
                            (into {} (map (fn [{:keys [episode-id scene]}]
                                            [(:id scene)
                                             {:episode-id episode-id
                                              :ended-at (:ended-at scene)
                                              :gist (:gist scene)
                                              :tokens (score/token-set (str (:gist scene) " " (:text scene)))}])
                                          pairs))))
            {:new (count fresh)
             :skipped-routine skipped-routine
             :rows rows}))))))
