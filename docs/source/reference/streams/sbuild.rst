Building an Arbitrary Stream
############################

``sbuild`` lets you build an arbitrary stream.
The compiler internally translates each stream-related operator (:func:`StmMap`, :func:`StmZip`, etc.) to an ``sbuild`` expression.

..
    TODO: Introduce `sbuild` with examples (constant, counter, map, zip, etc.)

..
    TODO: Explain motivation for sbuild (similarity to 'scan')?

..
    TODO: Explain restriction on delay annotations (value relative to global epoch must always be non-negative)

Omitting the Output Register
----------------------------

By default, each ``sbuild`` expression will be translated to a VHDL component with a register at the output.
This can even be observed in the REPL when the handshake protocol is disabled;
one element is added to the physical prefix for each stream operator (e.g., :func:`StmMap`).

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_out_reg.repl.txt

..
    TODO: Explain default behaviour (how does the compiler choose when to omit the register; how is the delay annotation updated if the register is omitted)

``sbuild#`` explicitly instructs the compiler to include the output register, while
``sbuild!`` explicit instructs the compiler to *omit* the output register.
In the following example, notice especially how ``sbuild#(4 @ 1) ...`` is the same stream as ``sbuild!(4 @ 0) ...``, but the former has more latency (due to the output register).

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_hash_vs_bang.repl.txt

``sbuild(n @ d) ...`` will be translated to either ``sbuild#(n @ d) ...`` or ``sbuild!(n @ d-1) ...``.
The compiler will take into account the combinational delay of the output, for example.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_out_reg_auto.repl.txt
