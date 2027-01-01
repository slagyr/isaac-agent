(ns isaac.section.buoy)

(defn section [_]
  {:text "The buoy is afloat."})

(defn diagnostics [_]
  {:text "Run the buoy diagnostics." :requires-tool "exec__run"})
