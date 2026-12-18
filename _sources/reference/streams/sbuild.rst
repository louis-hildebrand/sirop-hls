Building an Arbitrary Stream
############################

``sbuild`` lets you build an arbitrary stream.
The compiler internally translates each stream-related operator (:func:`StmMap`, :func:`StmZip`, etc.) to an ``sbuild`` expression.

Examples: Basic Features
------------------------

Output Data
^^^^^^^^^^^

One of the simplest possible uses of ``sbuild`` is for building a stream of constants (as in :func:`StmCst`).

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_const.repl.txt

Accumulators
^^^^^^^^^^^^

.. _sbuild-counter:

``sbuild`` can have some accumulators, like the one in :func:`StmReduce`.
A simple example of this would be a counter stream (as in :func:`StmCount` or :func:`StmCount2D`).

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_accumulators.repl.txt

Producers
^^^^^^^^^

``sbuild`` can also have some input streams, i.e., "producers" (as in :func:`StmMap` or :func:`StmZip`).
The data from those producer streams can be accessed using ``sdata``.

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_producers.repl.txt

Valid
^^^^^

The "valid" expression can be used to filter the output (as in :func:`StmReduce`).

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_valid.repl.txt

It is an error if the "valid" expression evaluates to ``undefined``.

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_valid_undefined.repl.txt

Ready
^^^^^

The "ready" expression for a given producer can be used to exert backpressure (as in :func:`StmConcat`).
The producer will not advance to the next element until the "ready" expression evaluates to ``true``.

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_ready.repl.txt

It is an error if the "ready" expression evaluates to ``undefined``.

.. literalinclude:: /code-examples/reference/streams/handshake/sbuild_ready_undefined.repl.txt

..
    TODO: Explain motivation for sbuild (similarity to 'scan')?

Examples: Delay Annotations
---------------------------

When the handshake protocol is disabled, ``sbuild`` expressions should have *delay annotations* to specify the timing of various events:

* When is the output valid?
* When are the accumulators updated?
* When is the data from the producers supposed to arrive?

There are three variants of ``sbuild``, which differ in the timing of the output:

1. With ``sbuild#``, there is a register at the output. This adds one cycle of latency.
2. With ``sbuild!``, there is no register.
3. With ``sbuild``, the compiler automatically chooses either ``sbuild#`` or ``sbuild!``, depending on the combinational latency of the output expression. Use the output delay annotation you would use in ``sbuild#``; if the compiler instead chooses ``sbuild!``, it will decrease the delay annotation by one cycle.

The following expressions, which correspond to ``s.StmMap(x => x + 5)``, illustrate the difference between ``sbuild#`` and ``sbuild!``.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_hash_vs_bang.repl.txt

+------+------------------+------------------------------+------------------------------+
| Time |     ``sdata(p)`` |                  ``sbuild!`` |                  ``sbuild#`` |
|      |                  +------------------+-----------+------------------+-----------+
|      |                  |             Data |     Valid |             Data |     Valid |
+======+==================+==================+===========+==================+===========+
|   -1 |       ``100:u8`` |       ``105:u8`` | ``false`` | ``undefined:u8`` | ``false`` |
+------+------------------+------------------+-----------+------------------+-----------+
|    0 |         ``1:u8`` |         ``6:u8`` |  ``true`` |       ``105:u8`` | ``false`` |
+------+------------------+------------------+-----------+------------------+-----------+
|    1 |         ``2:u8`` |         ``7:u8`` |  ``true`` |         ``6:u8`` |  ``true`` |
+------+------------------+------------------+-----------+------------------+-----------+
|    2 |         ``3:u8`` |         ``8:u8`` |  ``true`` |         ``7:u8`` |  ``true`` |
+------+------------------+------------------+-----------+------------------+-----------+
|    3 | ``undefined:u8`` | ``undefined:u8`` | ``false`` |         ``8:u8`` |  ``true`` |
+------+------------------+------------------+-----------+------------------+-----------+

Output and Accumulator Delay Annotations
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^

The following counter stream examples demonstrate delay annotations for the accumulators.
When the accumulator's delay annotation is ``@ 1``, the value remains ``0:u8`` for :math:`t < 1` and is assigned the new value ``a + 1`` for :math:`t \geq 1`.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_count.repl.txt

==== ======== =========== ============
Time    ``a`` Output data Output valid
==== ======== =========== ============
   0 ``0:u8``    ``0:u8``     ``true``
   1 ``1:u8``    ``1:u8``     ``true``
   2 ``2:u8``    ``2:u8``     ``true``
   3 ``3:u8``    ``3:u8``     ``true``
   4 ``4:u8``    ``4:u8``     ``true``
==== ======== =========== ============

Suppose we increase the output delay by 2 without changing the accumulator delay.
The accumulator will still be updated at every cycle starting at :math:`t = 1`.
However, the first valid output will be at :math:`t = 2`.
Therefore, the first valid output will be ``a = 2:u8``.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_count_out_delay.repl.txt

==== ======== =========== ============
Time    ``a`` Output data Output valid
==== ======== =========== ============
   0 ``0:u8`` ``0:u8``       ``false``
   1 ``1:u8`` ``1:u8``       ``false``
   2 ``2:u8`` ``2:u8``        ``true``
   3 ``3:u8`` ``3:u8``        ``true``
   4 ``4:u8`` ``4:u8``        ``true``
   5 ``5:u8`` ``5:u8``        ``true``
   6 ``6:u8`` ``6:u8``        ``true``
==== ======== =========== ============

Conversely, suppose we increase the accumulator delay by 2 without changing the output delay.
Then the accumulator will remain at ``0:u8`` for 2 cycles longer.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_count_acc_delay.repl.txt

==== ======== =========== ============
Time    ``a`` Output data Output valid
==== ======== =========== ============
   0 ``0:u8``    ``0:u8``     ``true``
   1 ``0:u8``    ``0:u8``     ``true``
   2 ``0:u8``    ``0:u8``     ``true``
   3 ``1:u8``    ``1:u8``     ``true``
   4 ``2:u8``    ``2:u8``     ``true``
==== ======== =========== ============

Producer Delay Annotations
^^^^^^^^^^^^^^^^^^^^^^^^^^

Delay annotations for the producers work similarly.
For example, when zipping two streams, their delay annotations should match:

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_zip.repl.txt

==== ============= ============= ================== ============
Time ``sdata(p1)`` ``sdata(p2)``        Output data Output valid
==== ============= ============= ================== ============
  -1     ``88:u8``     ``99:u8`` ``(88:u8, 99:u8)``    ``false``
   0      ``0:u8``      ``5:u8``   ``(0:u8, 5:u8)``     ``true``
   1      ``1:u8``      ``6:u8``   ``(1:u8, 6:u8)``     ``true``
   2      ``2:u8``      ``7:u8``   ``(2:u8, 7:u8)``     ``true``
   3      ``3:u8``      ``8:u8``   ``(3:u8, 8:u8)``     ``true``
   4      ``4:u8``      ``9:u8``   ``(4:u8, 9:u8)``     ``true``
==== ============= ============= ================== ============

If the delay annotations do not match, then one stream will be delayed relative to the other.

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_zip_delayed.repl.txt

==== ============= ================ ====================== ============
Time ``sdata(p1)``    ``sdata(p2)``            Output data Output valid
==== ============= ================ ====================== ============
  -1     ``88:u8``        ``99:u8``     ``(88:u8, 99:u8)``    ``false``
   0     ``88:u8``         ``5:u8``      ``(88:u8, 5:u8)``     ``true``
   1     ``88:u8``         ``6:u8``      ``(88:u8, 6:u8)``     ``true``
   2      ``0:u8``         ``7:u8``       ``(0:u8, 7:u8)``     ``true``
   3      ``1:u8``         ``8:u8``       ``(1:u8, 8:u8)``     ``true``
   4      ``2:u8``         ``9:u8``       ``(2:u8, 9:u8)``     ``true``
==== ============= ================ ====================== ============

Absolute and Relative Delays
^^^^^^^^^^^^^^^^^^^^^^^^^^^^

Only the *relative* values of the delay annotations matter.
For example, notice how the following two expressions are identical:

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_zip_with_index.repl.txt

In the first case, producer ``p`` has valid data at some clock cycle we call 0.
The output is then valid at time 0 (the same clock cycle) and accumulator ``i`` is updated starting at time 1 (one cycle later).
In the second case, producer ``p`` has valid data at some clock cycle we call -100.
The output is then valid at time -100 (the same clock cycle) and accumulator ``i`` is updated starting at time -99 (one cycle later).

The compiler automatically calculates the *absolute* time (in clock cycles after the ``reset`` signal is de-asserted) corresponding to each delay annotation.
All those values must be non-negative; in other words, the Sirop compiler does not currently support time travel.
This constaint affects expressions involving :func:`StmDrop`, which translates to something like the following ``sbuild`` expression:

.. literalinclude:: /code-examples/reference/streams/nohandshake/sbuild_drop.repl.txt
