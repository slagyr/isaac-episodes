;; Embed ONLY private benchmark questions with the already configured OpenAI
;; endpoint. Takes resolved config from `isaac config get --reveal`; never reads raw config.
;; clojure -M script/embed_baseline_queries.clj <cases.json> <output.json> <resolved-config.json>
(require '[cheshire.core :as json]
)
(let [[input output config-file] *command-line-args*]
  (when-not (and input output config-file)
    (throw (ex-info "Usage: embed_baseline_queries.clj <cases.json> <output.json> <config.json>" {})))
  (let [cfg (json/parse-string (slurp config-file) true)
        cases (json/parse-string (slurp input) true)]
    (when-not (and (= "text-embedding-3-small" (:model cfg)) (:api-key cfg))
      (throw (ex-info "Expected resolved OpenAI embeddings configuration" {})))
    (let [endpoint (str (:base-url cfg) "/embeddings")
          embed (fn [batch]
                  (let [conn (.openConnection (java.net.URL. endpoint))
                        body (json/generate-string {:model (:model cfg) :input (mapv :query batch)})]
                    (.setRequestMethod conn "POST")
                    (.setRequestProperty conn "Authorization" (str "Bearer " (:api-key cfg)))
                    (.setRequestProperty conn "Content-Type" "application/json")
                    (.setDoOutput conn true)
                    (with-open [out (.getOutputStream conn)] (.write out (.getBytes body "UTF-8")))
                    (with-open [in (.getInputStream conn)]
                      (mapv :embedding (:data (json/parse-string (slurp in) true))))))
          vectors (mapcat embed (partition-all 64 cases))]
      (spit output (json/generate-string (mapv #(assoc %1 :baseline %2) cases vectors))))))
