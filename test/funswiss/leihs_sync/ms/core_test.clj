(ns funswiss.leihs-sync.ms.core-test
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [funswiss.leihs-sync.ms.auth :as ms-auth]
   [funswiss.leihs-sync.ms.core :as ms]
   [org.httpkit.server :as http-server]))

(def config {:ms {:http-client-defaults {}}})

(defn json-response [status data]
  {:status status
   :headers {"Content-Type" "application/json"}
   :body (json/generate-string data)})

(def invalid-page-token-response
  (json-response 400 {:error {:code "Request_BadRequest"
                              :message "The page token is not valid."}}))

(defn read-list
  "Serves a list of two pages on a local port and reads it with seq-request.
  second-page gets the number of the request for the second page, from 1."
  [second-page]
  (let [requests* (atom [])
        base-url* (atom nil)
        handler (fn [{:keys [uri]}]
                  (swap! requests* conj uri)
                  (case uri
                    "/first" (json-response
                              200 {:value [{:id "1"} {:id "2"}]
                                   "@odata.nextLink" (str @base-url* "/second")})
                    "/second" (second-page
                               (count (filter #{"/second"} @requests*)))))
        server (http-server/run-server
                handler {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    (reset! base-url* (str "http://127.0.0.1:" (http-server/server-port server)))
    (try
      (with-redefs [ms-auth/add-auth-header (fn [request _] request)
                    ms/LIST_RESTART_DELAY_MS 1]
        {:result (try (doall (ms/seq-request config {:url (str @base-url* "/first")}))
                      (catch clojure.lang.ExceptionInfo ex ex))
         :requests @requests*})
      (finally (http-server/server-stop! server)))))

(def second-page-response (json-response 200 {:value [{:id "3"}]}))

(deftest seq-request-test
  (testing "reads all pages"
    (is (= {:result [{:id "1"} {:id "2"} {:id "3"}]
            :requests ["/first" "/second"]}
           (read-list (constantly second-page-response)))))

  (testing "invalid page token: reads again from the first page, no entry twice"
    (is (= {:result [{:id "1"} {:id "2"} {:id "3"}]
            :requests ["/first" "/second" "/first" "/second"]}
           (read-list #(if (= % 1)
                         invalid-page-token-response
                         second-page-response)))))

  (testing "invalid page token every time: stops after the limit and throws"
    (let [{:keys [result requests]} (read-list
                                     (constantly invalid-page-token-response))]
      (is (= 400 (:status (ex-data result))))
      (is (= (* 2 (inc ms/MAX_LIST_RESTARTS)) (count requests)))))

  (testing "other errors: no restart"
    (doseq [response [(json-response 400 {:error {:code "Request_BadRequest"
                                                  :message "Other."}})
                      (json-response 403 {:error {:message "The page token is not valid."}})]]
      (let [{:keys [result requests]} (read-list (constantly response))]
        (is (= (:status response) (:status (ex-data result))))
        (is (= ["/first" "/second"] requests))))))
