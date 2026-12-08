/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.RequestScoped;

/** The authenticated builder for the current request, set by {@link BuilderAuthFilter}. */
@RequestScoped
public class BuilderRequestContext {
  private Long id;
  private String name;

  /** The authenticated builder's id. */
  public Long id() {
    return id;
  }

  /** The authenticated builder's display name. */
  public String name() {
    return name;
  }

  void set(Builder builder) {
    this.id = builder.id;
    this.name = builder.name;
  }
}
