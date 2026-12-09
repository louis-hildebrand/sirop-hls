Building an Arbitrary Stream
############################

``sbuild`` lets you build an arbitrary stream.
The compiler internally translates each stream-related operator (:func:`StmMap`, :func:`StmZip`, etc.) to an ``sbuild`` expression.

Examples: Basic Features
------------------------

One of the simplest possible uses of ``sbuild`` is for building a stream of constants (as in :func:`StmCst`).

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_const.repl.txt

.. _sbuild-counter:

``sbuild`` can have some accumulators, like the one in :func:`StmReduce`.
A simple example of this would be a counter stream (as in :func:`StmCount` or :func:`StmCount2D`).

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_accumulators.repl.txt

``sbuild`` can also have some input streams, i.e., "producers" (as in :func:`StmMap` or :func:`StmZip`).
The data from those producer streams can be accessed using ``sdata``.

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_producers.repl.txt

..
    TODO: Show example with valid != true (e.g., StmReduce?)

..
    TODO: Show example with ready != true (e.g., interleaving two streams?)

Examples: Delay Annotations
---------------------------

When the handshake protocol is disabled, ``sbuild`` expressions should have *delay annotations* to specify the timing of various events:

* When is the output valid?
* When can the accumulators be updated?
* When is the data from the producers supposed to arrive?

..
    TODO: I need to introduce sbuild# vs sbuild! here

Output and Accumulator Delays
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^

For example, when the handshake protocol is disabled, the :ref:`counter example <sbuild-counter>` can be written as follows.
We add the delay annotation ``@ 1`` on the accumulator, since it is first updated at time step ``t = 1``.
We similarly add the delay annotation ``@ 1`` on the stream output.
This delay assumes there will be a register at the output of ``sbuild``; see :ref:`sbuild-out-reg` for details.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_count.repl.txt

==== ======== ============= ============
Time    ``a``   Output data Output valid
==== ======== ============= ============
   0 ``0:u8`` ``undefined``    ``false``
   1 ``1:u8``      ``0:u8``     ``true``
   2 ``2:u8``      ``1:u8``     ``true``
   3 ``3:u8``      ``2:u8``     ``true``
   4 ``4:u8``      ``3:u8``     ``true``
   5 ``5:u8``      ``4:u8``     ``true``
==== ======== ============= ============

Suppose we increase the output delay by 2 without changing the accumulator delay.
The accumulator will still be updated at every cycle starting at ``t = 1``.
However, the first valid output will be at ``t = 3``.
Therefore, the first valid output will be ``a = 2``.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_count_out_delay.repl.txt

==== ======== ============= ============
Time    ``a``   Output data Output valid
==== ======== ============= ============
   0 ``0:u8`` ``undefined``    ``false``
   1 ``1:u8``      ``0:u8``    ``false``
   2 ``2:u8``      ``1:u8``    ``false``
   3 ``3:u8``      ``2:u8``     ``true``
   4 ``4:u8``      ``3:u8``     ``true``
   5 ``5:u8``      ``4:u8``     ``true``
   6 ``6:u8``      ``5:u8``     ``true``
   7 ``7:u8``      ``6:u8``     ``true``
==== ======== ============= ============

Conversely, suppose we increase the accumulator delay by 2 without changing the output delay.
Then the accumulator will remain at 0 for 2 cycles longer.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_count_acc_delay.repl.txt

==== ======== ============= ============
Time    ``a``   Output data Output valid
==== ======== ============= ============
   0 ``0:u8`` ``undefined``    ``false``
   1 ``0:u8``      ``0:u8``     ``true``
   2 ``0:u8``      ``0:u8``     ``true``
   3 ``1:u8``      ``0:u8``     ``true``
   4 ``2:u8``      ``1:u8``     ``true``
   5 ``3:u8``      ``2:u8``     ``true``
==== ======== ============= ============

Producer Delay Annotations
^^^^^^^^^^^^^^^^^^^^^^^^^^

Delay annotations for the producers work similarly.
For example, when zipping two streams, their delay annotations should match:

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_zip.repl.txt

==== ================ ================ ====================== ============
Time    ``sdata(p1)``    ``sdata(p2)``            Output data Output valid
==== ================ ================ ====================== ============
  -1        ``88:u8``        ``99:u8`` ``undefined:(u8, u8)``    ``false``
   0         ``0:u8``         ``5:u8``     ``(88:u8, 99:u8)``    ``false``
   1         ``1:u8``         ``6:u8``       ``(0:u8, 5:u8)``     ``true``
   2         ``2:u8``         ``7:u8``       ``(1:u8, 6:u8)``     ``true``
   3         ``3:u8``         ``8:u8``       ``(2:u8, 7:u8)``     ``true``
   4         ``4:u8``         ``9:u8``       ``(3:u8, 8:u8)``     ``true``
   5 ``undefined:u8`` ``undefined:u8``       ``(4:u8, 9:u8)``     ``true``
==== ================ ================ ====================== ============

If the delay annotations do not match, then one stream will be delayed relative to the other.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_zip_delayed.repl.txt

==== ================ ================ ====================== ============
Time    ``sdata(p1)``    ``sdata(p2)``            Output data Output valid
==== ================ ================ ====================== ============
  -1        ``88:u8``        ``99:u8`` ``undefined:(u8, u8)``    ``false``
   0        ``88:u8``         ``5:u8``     ``(88:u8, 99:u8)``    ``false``
   1        ``88:u8``         ``6:u8``      ``(88:u8, 5:u8)``     ``true``
   2         ``0:u8``         ``7:u8``      ``(88:u8, 6:u8)``     ``true``
   3         ``1:u8``         ``8:u8``       ``(0:u8, 7:u8)``     ``true``
   4         ``2:u8``         ``9:u8``       ``(1:u8, 8:u8)``     ``true``
   5         ``3:u8`` ``undefined:u8``       ``(2:u8, 9:u8)``     ``true``
==== ================ ================ ====================== ============

..
    TODO: Explain motivation for sbuild (similarity to 'scan')?

..
    TODO: Explain restriction on delay annotations (value relative to global epoch must always be non-negative)

.. _sbuild-out-reg:

Omitting the Output Register
----------------------------

By default, each ``sbuild`` expression will be translated to a VHDL component with a register at the output.
This can be observed in the REPL when the handshake protocol is disabled;
one element is added to the physical prefix for each stream operator (e.g., :func:`StmMap`).

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_out_reg.repl.txt

..
    TODO: Explain default behaviour (how does the compiler choose when to omit the register; how is the delay annotation updated if the register is omitted)

``sbuild#`` explicitly instructs the compiler to include the output register, while
``sbuild!`` explicit instructs the compiler to *omit* the output register.
In the following example, notice especially how ``sbuild#(4 @ 1) ...`` is the same stream as ``sbuild!(4 @ 0) ...``, but the former has more latency (due to the output register).

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_hash_vs_bang.repl.txt

``sbuild(n @ d) ...`` will be translated to either ``sbuild#(n @ d) ...`` or ``sbuild!(n @ d-1) ...``.
The compiler will choose based on the combinational delay of the output expression.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_out_reg_auto.repl.txt
