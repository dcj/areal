(ns areal.helper
  "Geometry and fixtures for the tests, and a naive apportionment to check the
  indexed one against."
  (:require [areal.geometry :as geom]
            [clojure.data.csv :as csv]
            [clojure.java.io :as io])
  (:import (org.locationtech.jts.geom Geometry)
           (org.locationtech.jts.io WKTReader)))

;; ---------------------------------------------------------------------------
;; Geometry by hand

(defn wkt
  "Returns the JTS geometry S describes.

  A fresh reader each call: WKTReader holds parse state and nothing here is
  hot enough to share one."
  ^Geometry [^String s]
  (.read (WKTReader.) s))

(defn rect
  "Returns the axis-aligned rectangle [X0 Y0] to [X1 Y1] as a JTS polygon."
  ^Geometry [x0 y0 x1 y1]
  (wkt (str "POLYGON ((" x0 " " y0 ", " x1 " " y0 ", " x1 " " y1 ", "
            x0 " " y1 ", " x0 " " y0 "))")))

(defn source
  "Returns a source map over GEOMETRY carrying PROPERTIES."
  [geometry properties]
  {:geometry geometry :properties properties})

(defn target
  "Returns a target map over GEOMETRY."
  [geometry]
  {:geometry geometry})

(defn apportioned-value
  "Returns the one apportioned value on RESULT, where the call named one quantity."
  [result k]
  (get (:properties result) k))

(defn close-to?
  "True where A and B agree to within TOLERANCE, or to 1e-9 of B's magnitude."
  ([a b] (close-to? a b (* 1e-9 (max 1.0 (abs (double b))))))
  ([a b tolerance]
   (and (some? a) (<= (abs (- (double a) (double b))) (double tolerance)))))

;; ---------------------------------------------------------------------------
;; The naive apportionment the index has to agree with

(defn naive-extensive
  "Returns each target's apportioned value computed without an index.

  Every source is tested against every target, which is what the STRtree
  replaces, so a disagreement between this and `areal.core/apportion` is the
  index changing an answer rather than finding it faster."
  [sources targets k]
  (mapv (fn [target]
          (let [tg (:geometry target)]
            (reduce (fn [acc s]
                      (let [clipped (geom/clip tg (:geometry s))]
                        (if (nil? clipped)
                          acc
                          (+ acc (* (double (get (:properties s) k))
                                    (/ (geom/area clipped) (geom/area (:geometry s))))))))
                    0.0
                    sources)))
        targets))

;; ---------------------------------------------------------------------------
;; The Santa Cruz fixture

(defn- rows
  "Returns the CSV at PATH under test/resources as maps keyed by its own header."
  [path]
  (with-open [r (io/reader (io/resource path))]
    (let [[header & data] (doall (csv/read-csv r))
          ks (mapv keyword header)]
      (mapv #(zipmap ks %) data))))

(defn santa-cruz-blocks
  "Returns the fixture's census blocks as sources carrying :population."
  []
  (mapv (fn [{:keys [geoid population wkt]}]
          (assoc (source (areal.helper/wkt wkt) {:population (parse-long population)})
                 :geoid geoid))
        (rows "santa-cruz-25/blocks.csv")))

(defn santa-cruz-cells
  "Returns the fixture's H3 cells as targets, each carrying the figures geo-grid
  measured for it: `:expected-exact`, `:expected-truncated` and the count of
  blocks that contribute to it."
  []
  (mapv (fn [{:keys [h3_index contributing_blocks
                     expected_long_truncated_per_block expected_exact_double wkt]}]
          (assoc (target (areal.helper/wkt wkt))
                 :h3/index h3_index
                 :contributing-blocks (parse-long contributing_blocks)
                 :expected-truncated (parse-long expected_long_truncated_per_block)
                 :expected-exact (parse-double expected_exact_double)))
        (rows "santa-cruz-25/cells.csv")))
