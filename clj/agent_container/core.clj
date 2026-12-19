(ns agent-container.core
  (:require
   [agent-container.docker :as docker]
   [agent-container.network :as network]
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.edn :as edn]
   [clojure.set :as set]
   [clojure.string :as string]
   [clojure.test :refer [deftest is]])
  (:import
   [java.io File]))

(defn get-password [key-name]
  (try
    (:out (process/shell {:out :string} (str "security find-generic-password -s " key-name " -a " key-name " -w")))
    (catch Throwable _throwable
      "")))

(defn- volume-flags [volumes]
  (assert (even? (count volumes))
          "Volumes must be pairs of host-path and container-path")
  (->> volumes
       (partition 2)
       (map (fn [[host-path container-path]]
              (str "-v \"" host-path ":" container-path "\"")))
       (string/join " ")))

(deftest test-volume-flags
  (is (= "-v \"/a:/b\"" (volume-flags ["/a" "/b"])))
  (is (= "-v \"/a:/b\" -v \"/c:/d\"" (volume-flags ["/a" "/b" "/c" "/d"])))
  (is (= "" (volume-flags [])))
  (is (thrown? AssertionError (volume-flags ["/a"]))))

(def configuration-directory (str (System/getenv "HOME")
                                  "/.config/agent-container"))

(defn configuration []
  (-> (str configuration-directory "/configuration.edn")
      (slurp)
      (edn/read-string)))

(defn api-key-environment-value-flag [api-key-name]
  (str "-e " (-> api-key-name
                 (string/upper-case)
                 (string/replace "-" "_"))
       "=\"" (string/trim (get-password api-key-name)) "\""))

(defn- copy-configuration-file-to-the-contaner [configuration-file-name-prefix file-name container-name]
  (process/shell (str "docker cp \""
                      configuration-directory
                      "/"
                      configuration-file-name-prefix
                      file-name
                      "\" \""
                      container-name
                      ":/root/.pi/agent/"
                      file-name
                      "\"")))

(defn run
  "  Runs the agent container. Optionally give arguments as an edn map.

  Optional prameters are:

  :volumes: must be a vector of source and target paths to be mounted
  to the container when it is created.  Note that if the container
  already exists, it must be removed before the volumes can be
  mounted.

  :container-name: overrides the current folder name as the container
  name.

  :mount-local-maven-repository?: mount ~/.m2/repository into the
  container and use that as a mirror for clojars and central.

  :configuration-file-name-prefix: a prefix added to the settings.json and
  configuration.json file names to select which files to copy into the
  container from ~/.config/agent-container/

  :do-not-restrict-network?

  :do-not-allow-network-access?

  an example:
  \"{:volumes [\\\"./resources\\\" \"/resources\"]}\""
  [& [arguments-edn]]
  (let [arguments (edn/read-string arguments-edn)
        home-directory (System/getenv "HOME")
        configuration (configuration)
        container-name (or (:container-name arguments)
                           (docker/container-name))
        configuration-file-name-prefix (or (:configuration-file-name-prefix arguments)
                                           "")
        session-dir (str home-directory "/pi-sessions/" container-name)
        resources-dir (str (System/getenv "SOURCE_DIRECTORY") "/resources")
        container-did-not-exist? (empty? (:out (process/shell {:out :string :exit? true}
                                                              (format "docker ps -a --filter name=^%s$ --format '{{.Names}}'" container-name))))]

    (let [unknown-arguments (set/difference (set (keys arguments))
                                            #{:volumes
                                              :container-name
                                              :mount-local-maven-repository?
                                              :configuration-file-name-prefix
                                              :do-not-restrict-network?
                                              :do-not-allow-network-access?})]
      (assert (empty? unknown-arguments)
              (str "unknown arguments " unknown-arguments)))

    (if container-did-not-exist?
      (do (println "creating container" container-name)

          (fs/create-dirs session-dir)

          (process/shell {:inherit? true}
                         (format (str "docker create
                              --name %s
                              --init
                              --cap-drop=ALL
                              --cap-add=CHOWN
                              --cap-add=DAC_OVERRIDE
                              --cap-add=FOWNER
                              --cap-add=FSETID
                              --cap-add=SETFCAP
                              --cap-add=SETUID
                              --cap-add=SETGID
                              --security-opt=no-new-privileges
                              --memory=16g
                              --pids-limit=512
                              -v \"%s:/workspace\"
                              -e TAVILY_API_KEY=\"" (get-password "tavily-api-key") "\"
                              -e PI_CODING_AGENT_SESSION_DIR=/pi-sessions
                              %s
                              %s
                              -w /workspace
                              agent-container:latest")
                                 container-name
                                 (docker/current-working-directory)
                                 (volume-flags (concat (:volumes arguments)
                                                       [session-dir "/pi-sessions"]
                                                       (when (:mount-local-maven-repository? arguments)
                                                         [(str home-directory "/.m2/repository") "/host-maven-repository"])))
                                 (string/join " " (map api-key-environment-value-flag (:api-key-names configuration))))))

      (when (:volumes arguments)
        (println "The container must be removed before mounting volumes.")
        (System/exit 1)))

    (println "starting " container-name)
    (process/shell (format "docker start %s" container-name))
    (process/shell (format "docker cp \"%s/AGENTS.md\" \"%s:/root/.pi/agent/\"" resources-dir container-name))
    (process/shell (format "docker cp \"%s/bin\" \"%s:/root/\"" resources-dir container-name))

    (copy-configuration-file-to-the-contaner configuration-file-name-prefix
                                             "settings.json"
                                             container-name)

    (copy-configuration-file-to-the-contaner configuration-file-name-prefix
                                             "models.json"
                                             container-name)

    (copy-configuration-file-to-the-contaner ""
                                             "keybindings.json"
                                             container-name)

    (doseq [skill-dir (.listFiles (File. (str resources-dir "/skills")))]
      (when (.isDirectory skill-dir)
        (process/shell (format "docker cp \"%s\" \"%s:/root/.pi/agent/skills/%s\""
                               skill-dir
                               container-name
                               (.getName skill-dir)))))

    (process/shell (format "docker exec %s mkdir -p /root/.pi/agent/extensions" container-name))

    (doseq [extensions-dir (.listFiles (File. (str resources-dir "/extensions")))]
      (process/shell (format "docker cp \"%s\" \"%s:/root/.pi/agent/extensions/%s\""
                             extensions-dir
                             container-name
                             (.getName extensions-dir))))

    (process/shell (format "docker exec %s touch /root/this-is-an-agent-container" container-name))

    (when (and container-did-not-exist?
               (:mount-local-maven-repository? arguments))
      (println "executing add-host-maven-repository-to-leiningen")
      (process/shell (format "docker exec %s bash /root/bin/add-host-maven-repository-to-leiningen" container-name)))

    (if (:do-not-restrict-network? arguments)
      (println "NETWORK IS UNRESTRICTED")
      (apply network/restrict-network
             container-name
             (cond (:do-not-allow-network-access? arguments)
                   (do (println "no network access is allowed.")
                       ["host.docker.internal:8888"])

                   (:allowed-hosts configuration)
                   (do (println "allowing only" (count (:allowed-hosts configuration)) "hosts listed in the configuration.")
                       (:allowed-hosts configuration))

                   :else
                   (do (println "no allowed hosted are listed in the configuration")
                       ["host.docker.internal:8888"]))))

    (process/shell {:continue true}
                   (format "docker exec -it --detach-keys=ctrl-z,z %s bash" container-name))

    (process/shell (format "docker stop %s" container-name))))

(defn remove-container
  "  Removes the Docker container.

  Optionally give arguments as an edn map.

  Optional prameters are:

  :container-name: overrides the current folder name as the container
  name."
  {:command-name "remove"}
  [& [arguments-edn]]
  (process/shell {:continue true}
                 (str "docker rm "
                      (or (:container-name (edn/read-string arguments-edn))
                          (docker/container-name)))))

(defn bash
  "  Start bash shell in the running container."
  []
  (process/shell (str "docker exec -it --detach-keys='ctrl-z,z' " (docker/container-name) " bash")))

(defn copy-if-does-not-exists [source-path target-path]
  (when (not (fs/exists? target-path))
    (fs/copy source-path target-path)))

(defn build
  "  Build the container image and copy
  ~/.config/agent-container/settings.json into it. Must be run in the
  agent-container source directory.
  supported arguments:
  :no-cache?: pass \"--no-cache-\" parameter to docker build? Default: false"
  [& [arguments-map-edn]]
  (let [arguments (edn/read-string arguments-map-edn)]
    (fs/create-dirs "temp")
    (fs/copy (str (System/getenv "HOME") "/.config/agent-container/settings.json")
             "temp/user-settings.json"
             {:replace-existing true})
    (process/shell {:inherit? true}
                   (str "docker build "
                        (when (:no-cache? arguments)
                          "--no-cache ")
                        "-t agent-container:latest ."))))

(defn deploy
  "  Creates a symlink in ~/bin/agent-contaienr pointing to the
  agent-container script in this directory and copies default
  configuration files into ~/.config. Must be run in the
  agent-container source directory."
  []
  (let [home-directory (System/getenv "HOME")
        source-directory (System/getenv "SOURCE_DIRECTORY")]
    (process/shell {:inherit? true}
                   (str "ln -sf \""
                        source-directory
                        "/agent-container\" \""
                        home-directory
                        "/bin/agent-container\""))
    (let [config-directory (str home-directory "/.config/agent-container")]
      (fs/create-dirs config-directory)
      (doseq [file ["configuration.edn" "models.json" "settings.json" "keybindings.json"]]
        (copy-if-does-not-exists (str source-directory "/resources/" file)
                                 (str config-directory "/" file))))

    (println "Deployment ready.")))

(defn update-pi
  "  Updates pi in the container image. Runs \"/usr/bin/pi update\" in a
  temporary container, and if it succeeds, commits the result as the
  new agent-container:latest image with the command reset to
  \"sleep infinity\"."
  {:command-name "update-pi"}
  []
  (process/shell {:continue true}
                 "docker rm -f pi-update-tmp")
  (try
    (process/shell {:inherit? true}
                   "docker run --name pi-update-tmp agent-container:latest /usr/bin/pi update")
    (process/shell (str "docker commit"
                        " --change 'CMD [\"sleep\", \"infinity\"]'"
                        " pi-update-tmp agent-container:latest"))
    (finally
      (process/shell {:continue true}
                     "docker rm -f pi-update-tmp"))))

(defn container-name-command
  "  Prints the name of the docker container corresponding to this
  directory."
  {:command-name "container-name"} []
  (println (docker/container-name)))

(def commands [#'run
               #'remove-container
               #'bash
               #'network/restrict-network
               #'network/unrestrict-network
               #'container-name-command
               #'deploy
               #'update-pi
               #'build])

(defn command-name [command-var]
  (or (:command-name (meta command-var))
      (name (:name (meta command-var)))))

(defn -main [& command-line-arguments]
  (try (let [[given-command-name & arguments] command-line-arguments]
         (if-let [command (first (filter (fn [command]
                                           (= given-command-name
                                              (command-name command)))
                                         commands))]
           (apply command arguments)

           (do (println "Usage:")
               (println "------------------------")
               (println (->> commands
                             (map (fn [command-var]
                                    (str "## " (command-name command-var)
                                         ": "
                                         (:arglists (meta command-var))
                                         (when-let [doc (:doc (meta command-var))]
                                           (str "\n\n" doc)))))
                             (string/join "\n\n"))))))
       (finally (.flush *out*)
                (shutdown-agents))))
