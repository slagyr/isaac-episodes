;; Embed ONLY private benchmark questions with the already configured OpenAI
;; endpoint. Uses resolved config loader; never reads raw config or logs secrets.
;; clojure -M -Sdeps '{:paths ["../isaac-foundation/src"]}' script/embed_baseline_queries.clj <cases.json> <output.json>
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[isaac.config.api :as config]
         '[isaac.foundation.fs :as fs]
         '[isaac.session.episodes.recall.embedding.embeddings :as embeddings])
(let [[input output] *command-line-args*]
  (when-not (and input output)
    (throw (ex-info "Usage: embed_baseline_queries.clj <cases.json> <output.json>" {})))
  (let [root (str (System/getProperty "user.home") "/.isaac")
        fs* (fs/real-fs)
        cfg (config/resolved-slice [:episodes :embedding] {:root root :fs fs*})
        cases (json/parse-string (slurp input) true)]
    (when-not (and (= "text-embedding-3-small" (:model cfg)) (:api-key cfg))
      (throw (ex-info "Expected resolved OpenAI embeddings configuration" {})))
    (let [vectors (mapcat #(embeddings/embed-request! cfg (mapv :query %)) (partition-all 64 cases))]
      (spit output (json/generate-string (mapv #(assoc %1 :baseline %2) cases vectors))))))
