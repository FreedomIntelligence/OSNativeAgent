# Source and interface provenance

Product semantics derive from the source snapshot
`docs/agent/skill/amap-lbs-skill` at commit
`cc418173bed7eaad7f40b67a46a09fce69be84eb`.

The executable `maps_*` names and input schemas follow the map declarations in
`docs/agent/skill/didi-ride-skill/references/api_references.md` at commit
`eaaaf96d4e60c073a8e4021e24301afb52c134fb`.

The provider is `com.phoneuse.mgaode`. GUI and AppFunctions share the local POI
database, route matrix and `MapQueryPolicy`. The supported interface uses local
benchmark data; online heatmaps, travel-planner scripts and live traffic are
outside its contract.
