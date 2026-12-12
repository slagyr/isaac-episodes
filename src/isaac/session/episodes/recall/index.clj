(ns isaac.session.episodes.recall.index
  "Per-crew retrieval index with compact vectors and atomic episode segments."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [isaac.session.episodes.store :as store]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.session.episodes.recall.embedding :as embedding]
    [isaac.session.episodes.recall.score :as score]
    [isaac.agent.session.store.impl-common :as impl])
  (:import (java.nio ByteBuffer ByteOrder)
           (java.nio.file Files StandardCopyOption)
           (java.util UUID)))

(defn recall-dir [root crew]
  (str (impl/crew-sessions-dir root crew) "/recall"))

(defn index-path [root crew]
  (str (recall-dir root crew) "/index.edn"))

(defn vectors-path [root crew]
  (str (recall-dir root crew) "/vectors.bin"))

(defn- json-path [root crew]
  (str (recall-dir root crew) "/vectors.json"))

(defn- byte-row [v]
  (let [values (mapv double v)
        scale (reduce max 0.0 (map #(Math/abs %) values))
        bytes (byte-array (map #(byte (long (Math/round (* 127.0 (/ % (if (zero? scale) 1.0 scale)))))) values))
        norm (float (Math/sqrt (reduce + 0.0 (map #(* % %) bytes))))]
    {:vector bytes :scale scale :norm norm}))

(defn- encode-vectors [rows dims]
  (let [bytes (byte-array (* dims (count rows)))]
    (doseq [[i row] (map-indexed vector rows)]
      (System/arraycopy ^bytes (:vector row) 0 bytes (* i dims) dims))
    bytes))

(defn- decode-vectors [bytes dims row-count format]
  (let [width (if (= :int8-scaled format) 1 2)]
    (when (and bytes (or (pos? dims) (zero? row-count))
               (= (alength ^bytes bytes) (* width dims row-count)))
      (if (= :int8-scaled format)
        (mapv (fn [i] (java.util.Arrays/copyOfRange ^bytes bytes (* i dims) (* (inc i) dims)))
              (range row-count))
        (let [shorts (.asShortBuffer (doto (ByteBuffer/wrap bytes) (.order ByteOrder/LITTLE_ENDIAN)))
              data (short-array (* dims row-count))]
          (.get shorts data)
          (mapv (fn [i] (java.util.Arrays/copyOfRange data (* i dims) (* (inc i) dims)))
                (range row-count)))))))

(defn- read-vectors [fs* root crew meta]
  (let [rows (count (:rows meta))]
    (if (#{:short-le :int8-scaled} (:format meta))
      (when (and (= rows (:row-count meta))
                 (= rows (count (if (= :int8-scaled (:format meta)) (:scales meta) (:rows meta))))
                 (fs/exists? fs* (vectors-path root crew)))
        (decode-vectors (fs/read-bytes fs* (vectors-path root crew) 0
                                       (fs/size fs* (vectors-path root crew)))
                        (:dims meta) rows (:format meta)))
      (when (and (nil? (:format meta)) (:scale meta) (fs/exists? fs* (json-path root crew)))
        (try
          (let [vectors (mapv int-array (json/parse-string (fs/slurp fs* (json-path root crew))))]
            (when (and (= rows (count vectors))
                       (every? #(= (:dims meta) (count %)) vectors)) vectors))
          (catch Exception _ nil))))))

(defn- byte-rows [meta vecs]
  (mapv (fn [row v scale]
          (let [packed (if (= :int8-scaled (:format meta))
                         {:vector v :scale scale
                          :norm (float (Math/sqrt (reduce + 0.0 (map #(* % %) v))))}
                         (byte-row v))]
            (merge row packed)))
        (:rows meta) vecs
        (if (= :int8-scaled (:format meta)) (:scales meta) (repeat nil))))

(defn- ->packed
  "Coerce a row vector to quantized ints (idempotent for int arrays)."
  [v]
  (cond
    (or (score/int-array? v) (score/short-array? v) (score/byte-array? v)) v
    (score/float-array? v) (score/quantize-vector v)
    :else                  (score/quantize-vector (score/normalize-vector v))))

(defonce ^:private search-cache (atom {}))

(defn- publish-manifest! [fs* from to]
  ;; RealFs/-move deletes the destination before rename, leaving a crash gap.
  ;; Files.move replaces it atomically; memory Fs has an atomic map swap.
  (if (instance? (class (fs/real-fs)) fs*)
    (Files/move (.toPath (java.io.File. from)) (.toPath (java.io.File. to))
                (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE
                                                StandardCopyOption/REPLACE_EXISTING]))
    (fs/move fs* from to)))

(defn- manifest-path [root crew]
  (str (recall-dir root crew) "/segments.edn"))

(defn- vocabulary [scenes]
  (vec (sort (set (mapcat :tokens (vals scenes))))))

(defn- pack-words [scenes]
  (let [vocab (vocabulary scenes)
        ids (zipmap vocab (range))
        df (int-array (count vocab))]
    (doseq [scene (vals scenes)
            term (set (:tokens scene))]
      (let [i (ids term)]
        (aset-int df i (inc (aget df i)))))
    {:vocabulary vocab
     :scenes (into {} (map (fn [[id scene]]
                             [id (update scene :tokens #(mapv ids %))]) scenes))
     :df (vec df)}))

(defn- extend-words [old additions]
  (let [old (or old {:rows [] :scenes {} :vocabulary [] :term-ids {} :df (int-array 0)})
        added-terms (->> additions vals (mapcat :tokens) set
                         (remove (:term-ids old)) sort vec)
        vocab (into (vec (:vocabulary old)) added-terms)
        ids (into (or (:term-ids old) {})
                  (map vector added-terms (range (count (:vocabulary old))
                                                 (+ (count (:vocabulary old)) (count added-terms)))))
        df (java.util.Arrays/copyOf ^ints (:df old) (count vocab))
        scenes (into (:scenes old)
                     (map (fn [[id scene]]
                            (let [terms (set (:tokens scene))]
                              (doseq [term terms]
                                (let [i (ids term)]
                                  (aset-int df i (inc (aget df i)))))
                              [id (assoc scene :tokens (int-array (map ids terms)))])) additions))]
    (assoc old :vocabulary vocab :term-ids ids :df df :scenes scenes)))

(defn- unpack-words [meta]
  (if-let [vocab (:vocabulary meta)]
    (let [ids (zipmap vocab (range))]
      {:scenes (when (:scenes meta)
                  (into {} (map (fn [[id scene]]
                                  [id (update scene :tokens int-array)]) (:scenes meta))))
       :df (when (:df meta) (int-array (:df meta))) :term-ids ids :vocabulary vocab})
    ;; Pre-vocabulary packed indexes already carry lexical sets and a string-keyed
    ;; df. Convert them on load, including the warm cache used by episode closes.
    ;; An index with no lexical scenes remains stale until a manual rebuild.
    (when (:scenes meta)
      (select-keys (extend-words nil (:scenes meta))
                   [:scenes :df :term-ids :vocabulary]))))


(declare segments)

(defn write-index!
  "Overwrite packed index.edn + vectors.bin. Vectors unit-normalized and
   quantized at write."
  ([fs* root crew rows] (write-index! fs* root crew rows nil))
  ([fs* root crew rows scenes]
  (let [packed    (mapv (fn [row]
                          (merge row (if (and (score/byte-array? (:vector row)) (:scale row) (:norm row))
                                       (select-keys row [:vector :scale :norm])
                                       (byte-row (->packed (:vector row))))))
                        rows)
        dims      (if (seq packed)
                    (count (:vector (first packed)))
                    0)
        model     (or (:model (last packed)) "")
        words     (when scenes (pack-words scenes))
        meta      {:format :int8-scaled
                   :scales (mapv :scale packed)
                   :row-count (count packed)
                   :dims  dims
                   :model model
                   :scale (long score/VECTOR_SCALE)
                   :scenes (:scenes words)
                   :vocabulary (:vocabulary words)
                   :df (:df words)
                   :rows  (mapv #(select-keys % [:session-id :episode-id :scene-id :kind :model])
                                packed)}
        meta-path (index-path root crew)
        vec-path  (vectors-path root crew)]
    (fs/mkdirs fs* (or (fs/parent meta-path) "/"))
    (fs/write-bytes fs* vec-path (encode-vectors packed dims))
    (fs/spit fs* meta-path (impl/write-edn meta))
    (when (fs/exists? fs* (json-path root crew))
      (fs/delete fs* (json-path root crew)))
    (when (fs/exists? fs* (manifest-path root crew))
      (let [old-segments (segments fs* root crew)]
        (fs/delete fs* (manifest-path root crew))
        (doseq [name old-segments
                ext [".edn" ".bin"]]
          (fs/delete fs* (str (recall-dir root crew) "/" name ext)))))
    (swap! search-cache dissoc [fs* root crew])
    packed)))

(defn- index-stamp [fs* path]
  [(fs/modified fs* path) (fs/size fs* path)])

(defn- load-index [fs* root crew]
  (when (fs/exists? fs* (index-path root crew))
    (let [meta (edn/read-string (fs/slurp fs* (index-path root crew)))
          vecs (read-vectors fs* root crew meta)]
      (when (and (:scale meta) vecs)
        (when (not= :int8-scaled (:format meta))
          (let [rows (byte-rows meta vecs)]
            (fs/write-bytes fs* (vectors-path root crew) (encode-vectors rows (:dims meta)))
            (fs/spit fs* (index-path root crew)
                     (impl/write-edn (assoc meta :format :int8-scaled :row-count (count rows)
                                            :scales (mapv :scale rows))))
            (when (fs/exists? fs* (json-path root crew)) (fs/delete fs* (json-path root crew)))))
        (assoc (unpack-words meta) :rows (byte-rows meta vecs))))))

(defn- segments [fs* root crew]
  (when (fs/exists? fs* (manifest-path root crew))
    (edn/read-string (fs/slurp fs* (manifest-path root crew)))))

(defn- load-search-index [fs* root crew]
  (let [base (load-index fs* root crew)
        additions (mapv (fn [name]
                          (let [meta (edn/read-string (fs/slurp fs* (str (recall-dir root crew) "/" name ".edn")))
                                bytes (fs/read-bytes fs* (str (recall-dir root crew) "/" name ".bin")
                                                     0 (fs/size fs* (str (recall-dir root crew) "/" name ".bin")))
                                format (or (:format meta) :short-le)
                                vecs (when (#{:short-le :int8-scaled} format)
                                       (decode-vectors bytes (:dims meta) (:row-count meta) format))]
                            (when (and vecs (= (:row-count meta) (count (:rows meta)))
                                       (or (not= format :int8-scaled)
                                           (= (:row-count meta) (count (:scales meta)))))
                              (when (not= :int8-scaled (:format meta))
                                (let [rows (byte-rows meta vecs)]
                                  (fs/write-bytes fs* (str (recall-dir root crew) "/" name ".bin")
                                                  (encode-vectors rows (:dims meta)))
                                  (fs/spit fs* (str (recall-dir root crew) "/" name ".edn")
                                           (impl/write-edn (assoc meta :format :int8-scaled
                                                                  :scales (mapv :scale rows))))))
                              {:rows (byte-rows meta vecs)
                               :scenes (into {} (map (fn [[id scene]]
                                                       [id (update scene :tokens
                                                                   #(set (map (:vocabulary meta) %)))])
                                                     (:scenes meta)))})))
                        (or (segments fs* root crew) []))]
    (when (and base (every? some? additions))
      (if (seq additions)
        (reduce (fn [acc {:keys [rows scenes]}]
                  (-> (extend-words acc scenes)
                      (update :rows into rows)))
                base additions)
        base))))

(defn read-search-index
  "Read lexical and vector index once per crew, until either file changes."
  [fs* root crew]
  (let [meta-path (index-path root crew)
        key [fs* root crew]
        stamp [(index-stamp fs* meta-path)
               (index-stamp fs* (vectors-path root crew))
               (index-stamp fs* (json-path root crew))
               (index-stamp fs* (manifest-path root crew))]]
    (if (= stamp (get-in @search-cache [key :stamp]))
      (get-in @search-cache [key :value])
      (let [value (load-search-index fs* root crew)]
        (swap! search-cache assoc key {:stamp stamp :value value})
        value))))

(defn read-index
  "Packed rows with byte vectors, or [] when absent or unreadable."
  [fs* root crew]
  (or (:rows (load-search-index fs* root crew)) []))

(defn- index-present? [fs* root crew]
  (some #(fs/exists? fs* %)
        [(index-path root crew) (vectors-path root crew)
         (json-path root crew) (manifest-path root crew)]))

(defn- readable-index [fs* root crew]
  (when (index-present? fs* root crew)
    (try
      (let [index (load-search-index fs* root crew)]
        (if index
          {:index index}
          {:error :index-unreadable :reason :invalid-index}))
      (catch Exception _
        {:error :index-unreadable :reason :invalid-index}))))

(defn- index-error [crew {:keys [reason]}]
  (log/error :recall/index-unreadable :crew crew :reason reason)
  {:error :index-unreadable
   :message (str "cannot read the recall index for crew " crew
                 "; rebuild it with isaac episodes index --crew " crew " --rebuild")})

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

(defn index-episode!
  "Commit only newly sealed scenes of one episode through an atomic segment manifest."
  [fs* root crew episode-id cfg]
  (let [state (readable-index fs* root crew)]
    (if (:error state)
      (index-error crew state)
      (let [ep (store/read-episode fs* root crew episode-id)
        current (:index state)
        model (or (configured-model cfg) "")
        existing (set (map row-key (:rows current)))
        scenes (remove nil? (store/list-scenes fs* root crew episode-id))
        needed (for [scene scenes
                     :when (not (:routine scene))
                     {:keys [kind text]} (scene-payloads scene)
                     :when (not (contains? existing [(:id scene) kind model]))]
                 {:session-id (or (:session-id ep) (:thread ep))
                  :episode-id episode-id :scene-id (:id scene) :kind kind :model model :text text})
        vectors (if (seq needed) (embed-batched cfg (mapv :text needed)) [])]
    (if (:error vectors)
      vectors
      (let [_ (when (and (seq needed) (nil? current))
                (write-index! fs* root crew [] {}))
            _ (when (and (seq needed) (nil? current))
                (read-search-index fs* root crew))
            fresh (mapv (fn [row v] (merge (dissoc row :text) (byte-row (->packed (score/normalize-vector v)))))
                        needed vectors)]
        (when (seq fresh)
          (let [name (str "segment-" (UUID/randomUUID))
                dir (recall-dir root crew)
                dims (count (:vector (first fresh)))
                seen (set (map :scene-id fresh))
                scene-data (into {} (for [scene scenes :when (contains? seen (:id scene))]
                                      [(:id scene) {:episode-id episode-id :ended-at (:ended-at scene)
                                                    :gist (:gist scene)
                                                    :tokens (score/token-set (str (:gist scene) " " (:text scene)))}]))
                words (pack-words scene-data)
                meta {:format :int8-scaled :scales (mapv :scale fresh)
                      :dims dims :row-count (count fresh) :rows (mapv #(dissoc % :vector :scale :norm) fresh)
                      :scenes (:scenes words) :vocabulary (:vocabulary words)}
                manifest (manifest-path root crew)
                next-segments (conj (vec (or (segments fs* root crew) [])) name)]
            (fs/mkdirs fs* dir)
            (fs/write-bytes fs* (str dir "/" name ".bin") (encode-vectors fresh dims))
            (fs/spit fs* (str dir "/" name ".edn") (impl/write-edn meta))
            (fs/spit fs* (str manifest ".tmp") (impl/write-edn next-segments))
            (publish-manifest! fs* (str manifest ".tmp") manifest)
            ;; Only the new scene words are converted; old arrays and rows stay shared.
            (when-let [cached (get @search-cache [fs* root crew])]
              (let [value (-> (extend-words (:value cached) scene-data)
                              (update :rows into fresh))
                    stamp [(index-stamp fs* (index-path root crew))
                           (index-stamp fs* (vectors-path root crew))
                           (index-stamp fs* (json-path root crew))
                           (index-stamp fs* manifest)]]
                (swap! search-cache assoc [fs* root crew] {:stamp stamp :value value})))))
        {:new (count fresh) :rows (into (vec (:rows current)) fresh)}))))))

(defn index-crew!
  "Embed sealed scenes into the per-crew packed index.

   Returns {:new N} on success, or {:error :no-embedding :message ...}.
   `--rebuild` (`:rebuild? true`) drops existing rows first."
  [fs* root crew cfg {:keys [rebuild?]}]
  ;; OpenAI-compatible /embeddings rejects empty input; ollama did not.
  (let [state (when-not rebuild? (readable-index fs* root crew))
        embedder-result (when-not (:error state) (embedding/embed-texts cfg ["ok"]))]
    (cond
      (:error state) (index-error crew state)
      (:error embedder-result) embedder-result
      :else
      (let [model    (or (configured-model cfg) "")
            existing (if rebuild? [] (vec (:rows (:index state))))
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
