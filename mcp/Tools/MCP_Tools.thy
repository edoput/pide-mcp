theory MCP_Tools
  imports "MCP-Tool-Library.MCP_Tool_Library"
begin

text \<open>Retain the server theory's qualified activation attribute name.\<close>
setup \<open>Attrib.setup \<^binding>\<open>mcp_tools\<close> MCP_Tool.add_del_attribute
  "activation of MCP tools in the context"\<close>

section \<open>Demo tool\<close>

text \<open>Registered through the commands above — the production heap
exercises the isar surface itself, not just the ML layer under it.\<close>

mcp_tool shout (description \<open>uppercase the input\<close>)
  for input \<open>tool input\<close> :: "string"
  = run \<open>fn _ => fn {input} => String.map Char.toUpper input\<close>

text \<open>The production fixtures exercise scalar and nested list-of-record
inputs through the recursive schema encoder used by the live bridge.\<close>
ML \<open>type edit = {old_text: string, new_text: string}\<close>

mcp_codec edit = \<open>
  MCP_Codec.object
    [MCP_Codec.field "old_text" MCP_Codec.string "text to replace" true,
     MCP_Codec.field "new_text" MCP_Codec.string "replacement text" true]
    (fn ctxt => fn path => fn entries =>
      {old_text = MCP_Codec.required MCP_Codec.string ctxt path entries "old_text",
       new_text = MCP_Codec.required MCP_Codec.string ctxt path entries "new_text"})
\<close>

mcp_tool edit_summary (description \<open>summarize structured edits for a file\<close>)
  for path \<open>file path\<close> and edits \<open>ordered edits\<close>
  :: "string \<Rightarrow> edit list"
  = run \<open>fn _ => fn {path, edits} =>
      path ^ ":" ^ string_of_int (length edits)\<close>
  (annotations read_only)

section \<open>Builtin tool mirrors\<close>

text \<open>The scala builtin table (mcp_server.scala, spec phase 3 "builtin
tools in the activation layer"; plans/builtin_activation) is mirrored
here so activation (\<open>[[mcp_tools add/del: ...]]\<close>, bundles) is uniform
across both implementation substrates -- builtins keep their scala
table (descriptions, json schemas, dispatch); only their NAMES also
live here. A mirror carries no executable body: Isabelle/Scala
dispatches builtin calls BEFORE consulting activation (tools/call
precedence, kept deliberately -- ASYMMETRIC CALLABILITY, a del'd
builtin stays callable, only unlisted), so \<^verbatim>\<open>run\<close> here is
unreachable in practice and errors loudly if ever invoked directly.
The DRIFT GATE (plans/builtin_activation, tested over the live bridge)
pins this list against the live scala table -- keep both in sync by
hand when a builtin is added, renamed, or removed.\<close>

ML \<open>
val _ =
  Context.>> (Context.map_theory (Named_Target.theory_map (fn lthy =>
    lthy
    |> fold (fn (name, description) => fn lthy =>
        lthy
        |> MCP_Tool.declare (Binding.name name)
            {description = description, schema = MCP_Codec.Object [],
             form = MCP_Tool.Builtin,
             (*INERT: tools_body filters Builtin rows out of ml_rows, so
               this value never reaches encode_row -- it must not
               replicate the scala row's real bucket (mcp_server.scala).*)
             annotations = MCP_Tool.default_annotations,
             run = fn _ => fn _ => error "builtin tool: dispatched Isabelle/Scala-side"}
        |> #2)
      [("unload_theory", "Remove a loaded theory from the prover."),
       ("verify", "Check a theory in the prover and report diagnostics about its proofs."),
       ("read_theory", "Read a theory from the prover, in cat -n format."),
       ("edit_theory", "Perform an exact string replacement in a theory the prover is checking."),
       ("write_theory", "Write a theory to the prover, overwriting if one exists."),
       ("list_sessions", "List all Isabelle sessions known to the server."),
       ("list_theories", "List all theories in a given Isabelle session."),
       ("search_sources", "Search theory source TEXT for a substring, like grep."),
       ("find_theories", "Find theories by NAME substring, like find."),
       ("doc_list", "List the Isabelle documentation catalog."),
       ("doc_read", "Read Isabelle documentation from its plain-text sources.")])));
\<close>

end
