package mhir.delay

sealed trait RegisterAnnotationInsertionStrategy
object RegisterAnnotationInsertionStrategy {

  /** Always implement `sbuild` as `sbuild#`.
    */
  final case object Always extends RegisterAnnotationInsertionStrategy

  /** Implement `sbuild` as either `sbuild#` or `sbuild!`, depending on the
    * combinational delay of the output expression.
    */
  final case object Auto extends RegisterAnnotationInsertionStrategy
}
